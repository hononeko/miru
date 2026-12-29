package app.hononeko.miru.http

import app.hononeko.miru.domain.error.ProblemDetails
import it.krzeminski.snakeyaml.engine.kmp.api.Load
import it.krzeminski.snakeyaml.engine.kmp.api.LoadSettings
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.PolymorphicKind
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.SerialKind
import kotlinx.serialization.descriptors.StructureKind

private const val MAX_YAML_CODE_POINTS = 8 * 1024 * 1024
private const val SCHEMA_REF_PREFIX = "#/components/schemas/"
private const val PARAM_REF_PREFIX = "#/components/parameters/"
private val PATH_TEMPLATE_PARAM_REGEX = Regex("\\{([^}]+)\\}")
private val HTTP_METHODS = setOf("get", "post", "put", "patch", "delete", "head", "options")

internal sealed interface RouteContract {
    data class Json(
        val request: KSerializer<*>? = null,
        val response: KSerializer<*>? = null,
        val requiredPatchFields: Set<String> = emptySet(),
    ) : RouteContract

    data object NoBody : RouteContract

    data object Binary : RouteContract

    data object Streaming : RouteContract

    data object Sse : RouteContract
}

internal data class NormalizedSchema(
    val refName: String?,
    val type: String?,
    val nullable: Boolean,
    val enumValues: Set<String>?,
    val properties: Map<String, Map<String, Any?>>,
    val required: Set<String>,
    val items: Map<String, Any?>?,
    val additionalProperties: Any?,
)

/**
 * Strict OpenAPI 3.x <-> `kotlinx.serialization` [SerialDescriptor] validator backed by
 * `snakeyaml-engine-kmp` (test-only classpath).
 */
internal class OpenApiSchemaParityValidator(
    specYaml: String,
) {
    private val root: Map<String, Any?> = parseYamlRoot(specYaml)
    private val components: Map<String, Any?> = root.stringMap("components")
    private val schemas: Map<String, Map<String, Any?>> =
        components.stringMap("schemas").mapValues { (_, value) -> value.asStringMap() }
    private val parameters: Map<String, Map<String, Any?>> =
        components.stringMap("parameters").mapValues { (_, value) -> value.asStringMap() }
    private val paths: Map<String, Map<String, Any?>> =
        root.stringMap("paths").mapValues { (_, value) -> value.asStringMap() }

    private val visited = mutableSetOf<Triple<String, String, Boolean>>()

    fun validateAll(
        routeManifest: Map<app.hononeko.miru.http.auth.MountedApiRoute, RouteContract>,
        wireValueEnums: Map<String, Set<String>>,
        sseEventSchemas: Map<String, KSerializer<*>>,
    ): List<String> {
        val errors = mutableListOf<String>()

        validateRouteContracts(routeManifest, errors)
        validateProblemDetailsSchema(errors)
        validatePathParameters(errors)
        validateWireValueEnums(wireValueEnums, errors)
        validateSseEventSchemas(sseEventSchemas, errors)

        return errors
    }

    private fun validateProblemDetailsSchema(errors: MutableList<String>) {
        val raw = schemas["ProblemDetails"]
        if (raw == null) {
            errors += "Component schema 'ProblemDetails' missing from components.schemas"
            return
        }
        validateDescriptor(
            descriptor = ProblemDetails.serializer().descriptor,
            rawSchema = raw,
            path = "components.schemas.ProblemDetails",
            isResponse = true,
            errors = errors,
        )
    }

    private fun validateRouteContracts(
        routeManifest: Map<app.hononeko.miru.http.auth.MountedApiRoute, RouteContract>,
        errors: MutableList<String>,
    ) {
        for ((route, contract) in routeManifest) {
            val opMap = operationMap(route.method, route.path)
            if (opMap == null) {
                errors += "Route ${route.method} ${route.path} missing from OpenAPI paths"
                continue
            }
            when (contract) {
                is RouteContract.Json -> validateJsonContract(route, opMap, contract, errors)
                RouteContract.NoBody -> {
                    if (extractJsonRequestSchema(opMap) != null) {
                        errors += "${route.method} ${route.path}: manifest declares NoBody but OpenAPI has application/json requestBody"
                    }
                    val successJson = extractSuccessJsonResponseSchemas(opMap)
                    if (successJson.isNotEmpty()) {
                        errors += "${route.method} ${route.path}: manifest declares NoBody but OpenAPI has 2xx application/json response"
                    }
                }
                RouteContract.Binary, RouteContract.Streaming, RouteContract.Sse -> Unit
            }
        }
    }

    private fun validateJsonContract(
        route: app.hononeko.miru.http.auth.MountedApiRoute,
        opMap: Map<String, Any?>,
        contract: RouteContract.Json,
        errors: MutableList<String>,
    ) {
        val label = "${route.method} ${route.path}"
        val reqSchema = extractJsonRequestSchema(opMap)
        when {
            contract.request != null && reqSchema == null ->
                errors += "$label: manifest expects request ${contract.request.descriptor.serialName} but OpenAPI has no JSON requestBody"
            contract.request == null && reqSchema != null ->
                errors += "$label: OpenAPI defines JSON requestBody but manifest has request = null"
            contract.request != null && reqSchema != null ->
                validateDescriptor(
                    descriptor = contract.request.descriptor,
                    rawSchema = reqSchema,
                    path = "$label [request]",
                    isResponse = false,
                    errors = errors,
                    requiredPatchFields = contract.requiredPatchFields,
                )
        }

        val respSchemas = extractSuccessJsonResponseSchemas(opMap)
        when {
            contract.response != null && respSchemas.isEmpty() ->
                errors +=
                    "$label: manifest expects response ${contract.response.descriptor.serialName} " +
                        "but OpenAPI has no 2xx JSON response"
            contract.response == null && respSchemas.isNotEmpty() ->
                errors += "$label: OpenAPI defines 2xx JSON response but manifest has response = null"
            contract.response != null ->
                for ((statusCode, respSchema) in respSchemas) {
                    validateDescriptor(
                        descriptor = contract.response.descriptor,
                        rawSchema = respSchema,
                        path = "$label [response $statusCode]",
                        isResponse = true,
                        errors = errors,
                    )
                }
        }
    }

    private fun validatePathParameters(errors: MutableList<String>) {
        for ((pathTemplate, pathItem) in paths) {
            if (!pathTemplate.startsWith("/api/v1")) continue
            val templateParams = PATH_TEMPLATE_PARAM_REGEX.findAll(pathTemplate).map { it.groupValues[1] }.toSet()
            val pathLevelParams = extractPathParams(pathItem["parameters"])
            for ((rawMethod, rawOp) in pathItem) {
                val method = rawMethod.lowercase()
                if (method !in HTTP_METHODS) continue
                val opMap = rawOp.asStringMap()
                val opLevelParams = extractPathParams(opMap["parameters"])
                val merged = pathLevelParams + opLevelParams
                val declaredNames = merged.keys
                val missing = templateParams - declaredNames
                val extra = declaredNames - templateParams
                if (missing.isNotEmpty()) {
                    errors += "${method.uppercase()} $pathTemplate: missing OpenAPI path parameter(s): ${missing.sorted()}"
                }
                if (extra.isNotEmpty()) {
                    errors += "${method.uppercase()} $pathTemplate: undeclared OpenAPI path parameter(s): ${extra.sorted()}"
                }
                for ((name, paramMap) in merged) {
                    if (paramMap["required"] != true) {
                        errors += "${method.uppercase()} $pathTemplate: path parameter '$name' must have required: true"
                    }
                }
            }
        }
    }

    private fun validateWireValueEnums(
        wireValueEnums: Map<String, Set<String>>,
        errors: MutableList<String>,
    ) {
        for ((schemaName, expectedValues) in wireValueEnums) {
            val raw = schemas[schemaName]
            if (raw == null) {
                errors += "Wire-value enum schema '$schemaName' missing from components.schemas"
                continue
            }
            val normalized = normalizeSchema(raw)
            if (normalized.type != "string") {
                errors += "Wire-value enum '$schemaName': expected type 'string', found '${normalized.type}'"
            }
            if (normalized.enumValues != expectedValues) {
                errors +=
                    "Wire-value enum '$schemaName' mismatch: " +
                        "kotlin=${expectedValues.sorted()} vs openapi=${normalized.enumValues?.sorted()}"
            }
        }
    }

    private fun validateSseEventSchemas(
        sseEventSchemas: Map<String, KSerializer<*>>,
        errors: MutableList<String>,
    ) {
        for ((schemaName, serializer) in sseEventSchemas) {
            val raw = schemas[schemaName]
            if (raw == null) {
                errors += "SSE event schema '$schemaName' missing from components.schemas"
                continue
            }
            validateDescriptor(
                descriptor = serializer.descriptor,
                rawSchema = raw,
                path = "SSE:$schemaName",
                isResponse = true,
                errors = errors,
            )
        }
    }

    @OptIn(ExperimentalSerializationApi::class)
    private fun validateDescriptor(
        descriptor: SerialDescriptor,
        rawSchema: Map<String, Any?>,
        path: String,
        isResponse: Boolean,
        errors: MutableList<String>,
        requiredPatchFields: Set<String> = emptySet(),
    ) {
        if (descriptor.isInline) {
            errors += "$path: unhandled inline value class '${descriptor.serialName}'"
            return
        }
        if (descriptor.kind is PolymorphicKind) {
            errors += "$path: unhandled polymorphic descriptor '${descriptor.serialName}'"
            return
        }

        val normalized = normalizeSchema(rawSchema)
        if (normalized.nullable != descriptor.isNullable) {
            errors +=
                "$path (${descriptor.serialName}): nullability mismatch " +
                    "(kotlin isNullable=${descriptor.isNullable}, openapi nullable=${normalized.nullable})"
        }

        val refName = normalized.refName
        val isNamedComposite =
            descriptor.kind == StructureKind.CLASS ||
                descriptor.kind == StructureKind.OBJECT ||
                descriptor.kind == SerialKind.ENUM
        if (refName != null && isNamedComposite) {
            val visitKey = Triple(descriptor.serialName, refName, isResponse)
            if (!visited.add(visitKey)) {
                return
            }
        }

        when (descriptor.kind) {
            PrimitiveKind.STRING, PrimitiveKind.CHAR -> expectType(normalized, "string", path, descriptor, errors)
            PrimitiveKind.BOOLEAN -> expectType(normalized, "boolean", path, descriptor, errors)
            PrimitiveKind.BYTE, PrimitiveKind.SHORT, PrimitiveKind.INT, PrimitiveKind.LONG ->
                expectType(normalized, "integer", path, descriptor, errors)
            PrimitiveKind.FLOAT, PrimitiveKind.DOUBLE ->
                expectType(normalized, "number", path, descriptor, errors)
            SerialKind.ENUM -> validateEnumDescriptor(descriptor, normalized, path, errors)
            StructureKind.LIST -> validateListDescriptor(descriptor, normalized, path, isResponse, errors)
            StructureKind.MAP -> validateMapDescriptor(descriptor, normalized, path, isResponse, errors)
            StructureKind.CLASS, StructureKind.OBJECT ->
                validateObjectDescriptor(descriptor, normalized, path, isResponse, errors, requiredPatchFields)
            else -> errors += "$path: unhandled SerialKind ${descriptor.kind} for '${descriptor.serialName}'"
        }
    }

    private fun expectType(
        normalized: NormalizedSchema,
        expected: String,
        path: String,
        descriptor: SerialDescriptor,
        errors: MutableList<String>,
    ) {
        if (normalized.type != expected) {
            errors += "$path (${descriptor.serialName}): expected OpenAPI type '$expected', found '${normalized.type}'"
        }
    }

    @OptIn(ExperimentalSerializationApi::class)
    private fun validateEnumDescriptor(
        descriptor: SerialDescriptor,
        normalized: NormalizedSchema,
        path: String,
        errors: MutableList<String>,
    ) {
        expectType(normalized, "string", path, descriptor, errors)
        val expectedValues = (0 until descriptor.elementsCount).map { descriptor.getElementName(it) }.toSet()
        if (normalized.enumValues != expectedValues) {
            errors +=
                "$path (${descriptor.serialName}): enum mismatch " +
                    "kotlin=${expectedValues.sorted()} vs openapi=${normalized.enumValues?.sorted()}"
        }
    }

    @OptIn(ExperimentalSerializationApi::class)
    private fun validateListDescriptor(
        descriptor: SerialDescriptor,
        normalized: NormalizedSchema,
        path: String,
        isResponse: Boolean,
        errors: MutableList<String>,
    ) {
        expectType(normalized, "array", path, descriptor, errors)
        val itemSchema = normalized.items
        if (itemSchema == null) {
            errors += "$path (${descriptor.serialName}): OpenAPI array schema missing 'items'"
            return
        }
        validateDescriptor(
            descriptor = descriptor.getElementDescriptor(0),
            rawSchema = itemSchema,
            path = "$path[]",
            isResponse = isResponse,
            errors = errors,
        )
    }

    @OptIn(ExperimentalSerializationApi::class)
    private fun validateMapDescriptor(
        descriptor: SerialDescriptor,
        normalized: NormalizedSchema,
        path: String,
        isResponse: Boolean,
        errors: MutableList<String>,
    ) {
        expectType(normalized, "object", path, descriptor, errors)
        val keyKind = descriptor.getElementDescriptor(0).kind
        if (keyKind != PrimitiveKind.STRING && keyKind != SerialKind.ENUM) {
            errors += "$path (${descriptor.serialName}): unsupported map key kind $keyKind"
            return
        }
        val valueSchema = normalized.additionalProperties
        if (valueSchema is Map<*, *>) {
            validateDescriptor(
                descriptor = descriptor.getElementDescriptor(1),
                rawSchema = valueSchema.asStringMap(),
                path = "$path{}",
                isResponse = isResponse,
                errors = errors,
            )
        } else {
            errors += "$path (${descriptor.serialName}): OpenAPI map schema must define typed 'additionalProperties' object"
        }
    }

    @OptIn(ExperimentalSerializationApi::class)
    private fun validateObjectDescriptor(
        descriptor: SerialDescriptor,
        normalized: NormalizedSchema,
        path: String,
        isResponse: Boolean,
        errors: MutableList<String>,
        requiredPatchFields: Set<String> = emptySet(),
    ) {
        expectType(normalized, "object", path, descriptor, errors)
        val kotlinProps =
            (0 until descriptor.elementsCount).associate { i ->
                descriptor.getElementName(i) to descriptor.getElementDescriptor(i)
            }
        val specProps = normalized.properties

        val missingInSpec = (kotlinProps.keys - specProps.keys).sorted()
        val extraInSpec = (specProps.keys - kotlinProps.keys).sorted()
        if (missingInSpec.isNotEmpty()) {
            errors += "$path (${descriptor.serialName}): missing OpenAPI properties $missingInSpec"
        }
        if (extraInSpec.isNotEmpty()) {
            errors += "$path (${descriptor.serialName}): phantom OpenAPI properties $extraInSpec"
        }

        if (isResponse) {
            for (reqName in normalized.required.sorted()) {
                val propDescriptor = kotlinProps[reqName]
                if (propDescriptor != null && propDescriptor.isNullable) {
                    errors +=
                        "$path.$reqName (${descriptor.serialName}): nullable response property must not be in 'required' " +
                            "(MiruJson sets explicitNulls = false)"
                }
            }
        } else {
            val expectedRequired =
                (0 until descriptor.elementsCount)
                    .filterNot { descriptor.isElementOptional(it) }
                    .map { descriptor.getElementName(it) }
                    .toSet() + requiredPatchFields
            val missingRequired = (expectedRequired - normalized.required).sorted()
            val extraRequired = (normalized.required - expectedRequired).sorted()
            if (missingRequired.isNotEmpty()) {
                errors += "$path (${descriptor.serialName}): missing request 'required' properties $missingRequired"
            }
            if (extraRequired.isNotEmpty()) {
                errors += "$path (${descriptor.serialName}): extra request 'required' properties $extraRequired"
            }
        }

        for ((propName, propDescriptor) in kotlinProps) {
            val propSchema = specProps[propName] ?: continue
            validateDescriptor(
                descriptor = propDescriptor,
                rawSchema = propSchema,
                path = "$path.$propName",
                isResponse = isResponse,
                errors = errors,
            )
        }
    }

    private class SchemaAccumulator(
        var refName: String?,
        var nullable: Boolean,
        var type: String?,
        var enumValues: Set<String>?,
        val properties: MutableMap<String, Map<String, Any?>> = linkedMapOf(),
        val required: MutableSet<String> = linkedSetOf(),
        var items: Map<String, Any?>?,
        var additionalProperties: Any?,
    ) {
        fun mergeFrom(resolved: NormalizedSchema) {
            refName = refName ?: resolved.refName
            nullable = nullable || resolved.nullable
            type = type ?: resolved.type
            enumValues = enumValues ?: resolved.enumValues
            properties.putAll(resolved.properties)
            required.addAll(resolved.required)
            items = items ?: resolved.items
            additionalProperties = additionalProperties ?: resolved.additionalProperties
        }

        fun build(): NormalizedSchema =
            NormalizedSchema(
                refName = refName,
                type = type,
                nullable = nullable,
                enumValues = enumValues,
                properties = properties,
                required = required,
                items = items,
                additionalProperties = additionalProperties,
            )
    }

    private fun normalizeSchema(
        rawSchema: Map<String, Any?>,
        inheritedRefName: String? = null,
    ): NormalizedSchema {
        val acc =
            SchemaAccumulator(
                refName = inheritedRefName,
                nullable = rawSchema["nullable"] == true || typeListContainsNull(rawSchema["type"]),
                type = extractNonNullType(rawSchema["type"]),
                enumValues = (rawSchema["enum"] as? List<*>)?.map { it.toString() }?.toSet(),
                items = (rawSchema["items"] as? Map<*, *>)?.asStringMap(),
                additionalProperties = rawSchema["additionalProperties"],
            )

        // Form 1: direct $ref
        (rawSchema["\$ref"] as? String)?.let { directRef ->
            val targetName = directRef.removePrefix(SCHEMA_REF_PREFIX)
            acc.mergeFrom(normalizeSchema(resolveSchemaRef(directRef), inheritedRefName = targetName))
        }

        // Form 2: allOf: [$ref, ...] with optional outer nullable: true
        (rawSchema["allOf"] as? List<*>)?.forEach { branch ->
            val branchMap = (branch as? Map<*, *>)?.asStringMap() ?: return@forEach
            acc.mergeFrom(normalizeSchema(branchMap))
        }

        // Form 3: OAS 3.1 oneOf: [schema, { type: 'null' }]
        (rawSchema["oneOf"] as? List<*>)?.let { oneOf ->
            val branchMaps = oneOf.mapNotNull { (it as? Map<*, *>)?.asStringMap() }
            val nonNullBranches = branchMaps.filterNot { it["type"] == "null" }
            if (nonNullBranches.size < branchMaps.size) {
                acc.nullable = true
            }
            nonNullBranches.singleOrNull()?.let { acc.mergeFrom(normalizeSchema(it)) }
        }

        (rawSchema["properties"] as? Map<*, *>)?.forEach { (k, v) ->
            if (k != null && v is Map<*, *>) {
                acc.properties[k.toString()] = v.asStringMap()
            }
        }
        (rawSchema["required"] as? List<*>)?.forEach { item ->
            if (item != null) acc.required += item.toString()
        }

        return acc.build()
    }

    private fun resolveSchemaRef(ref: String): Map<String, Any?> {
        require(ref.startsWith(SCHEMA_REF_PREFIX)) { "Unsupported \$ref target: $ref" }
        val name = ref.removePrefix(SCHEMA_REF_PREFIX)
        return requireNotNull(schemas[name]) { "Unresolved OpenAPI schema \$ref: $ref" }
    }

    private fun extractPathParams(rawParams: Any?): Map<String, Map<String, Any?>> {
        val list = rawParams as? List<*> ?: return emptyMap()
        val result = linkedMapOf<String, Map<String, Any?>>()
        for (entry in list) {
            val map = (entry as? Map<*, *>)?.asStringMap() ?: continue
            val resolved =
                (map["\$ref"] as? String)?.let { ref ->
                    require(ref.startsWith(PARAM_REF_PREFIX)) { "Unsupported parameter \$ref: $ref" }
                    val name = ref.removePrefix(PARAM_REF_PREFIX)
                    requireNotNull(parameters[name]) { "Unresolved OpenAPI parameter \$ref: $ref" }
                } ?: map
            if (resolved["in"] == "path") {
                val name = resolved["name"]?.toString() ?: continue
                result[name] = resolved
            }
        }
        return result
    }

    private fun operationMap(
        method: String,
        path: String,
    ): Map<String, Any?>? = paths[path]?.get(method.lowercase())?.let { it as? Map<*, *> }?.asStringMap()

    private fun extractJsonRequestSchema(opMap: Map<String, Any?>): Map<String, Any?>? {
        val body = (opMap["requestBody"] as? Map<*, *>)?.asStringMap() ?: return null
        val content = (body["content"] as? Map<*, *>)?.asStringMap() ?: return null
        val json = (content["application/json"] as? Map<*, *>)?.asStringMap() ?: return null
        return (json["schema"] as? Map<*, *>)?.asStringMap()
    }

    private fun extractSuccessJsonResponseSchemas(opMap: Map<String, Any?>): List<Pair<String, Map<String, Any?>>> {
        val responses = (opMap["responses"] as? Map<*, *>)?.asStringMap() ?: return emptyList()
        return responses.entries
            .sortedBy { it.key }
            .mapNotNull { (code, value) ->
                if (!code.startsWith("2") || value !is Map<*, *>) return@mapNotNull null
                val content = (value.asStringMap()["content"] as? Map<*, *>)?.asStringMap() ?: return@mapNotNull null
                val json = (content["application/json"] as? Map<*, *>)?.asStringMap() ?: return@mapNotNull null
                val schema = (json["schema"] as? Map<*, *>)?.asStringMap() ?: return@mapNotNull null
                code to schema
            }
    }
}

private fun parseYamlRoot(yamlText: String): Map<String, Any?> {
    val settings = LoadSettings.builder().setCodePointLimit(MAX_YAML_CODE_POINTS).build()
    val loaded = Load(settings).loadOne(yamlText)
    return loaded.asStringMap()
}

private fun extractNonNullType(rawType: Any?): String? =
    when (rawType) {
        is String -> rawType.takeUnless { it == "null" }
        is List<*> -> {
            val nonNull = rawType.mapNotNull { it?.toString() }.filter { it != "null" }
            require(nonNull.size <= 1) { "Unsupported multi-type OpenAPI union: $rawType" }
            nonNull.singleOrNull()
        }
        else -> null
    }

private fun typeListContainsNull(rawType: Any?): Boolean =
    rawType is List<*> && rawType.any { it?.toString() == "null" }

private fun Any?.asStringMap(): Map<String, Any?> {
    val map = this as? Map<*, *> ?: return emptyMap()
    val result = LinkedHashMap<String, Any?>(map.size)
    for ((k, v) in map) {
        if (k != null) {
            result[k.toString()] = v
        }
    }
    return result
}

private fun Map<String, Any?>.stringMap(key: String): Map<String, Any?> = this[key].asStringMap()
