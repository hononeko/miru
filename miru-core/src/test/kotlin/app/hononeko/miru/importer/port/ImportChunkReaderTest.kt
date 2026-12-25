package app.hononeko.miru.importer.port

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class ImportChunkReaderTest :
    FunSpec({
        test("ImportChunkReader.fromBytes streams chunks with offset/length bounds and signals EOF cleanly") {
            val data = "hello-miru-chunk-reader".encodeToByteArray()
            val reader = ImportChunkReader.fromBytes(data)
            reader.isClosedForRead shouldBe false

            val buf = ByteArray(10) { 0x7F }
            // Zero-length read returns 0 without advancing cursor
            reader.readAvailable(buf, offset = 2, length = 0) shouldBe 0

            val out = mutableListOf<Byte>()
            while (true) {
                val n = reader.readAvailable(buf, offset = 2, length = 5)
                if (n < 0) break
                for (i in 0 until n) {
                    out += buf[2 + i]
                }
            }
            out.toByteArray() shouldBe data
            reader.isClosedForRead shouldBe true
            // Subsequent reads after EOF continue returning -1
            reader.readAvailable(buf, offset = 0, length = buf.size) shouldBe -1

            // Empty byte array immediately reports closed and returns -1
            val empty = ImportChunkReader.fromBytes(ByteArray(0))
            empty.isClosedForRead shouldBe true
            empty.readAvailable(buf, 0, buf.size) shouldBe -1
        }
    })
