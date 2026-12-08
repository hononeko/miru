package app.hononeko.miru.adapter.plex

import app.hononeko.miru.adapter.MediaUserLibraryAccess
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe

class PlexTvSharedServersXmlParserTest :
    FunSpec({
        test("partial share stays partial when owned is 1 or true") {
            val xml =
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <MediaContainer size="3">
                  <SharedServer id="101" userID="2002" allLibraries="0" owned="1" shared="1">
                    <Section id="11" key="1" title="Movies" type="movie" shared="1"/>
                    <Section id="12" key="2" title="TV Shows" type="show" shared="0"/>
                    <Section id="13" key="3" title="Music" type="artist" shared="1"/>
                  </SharedServer>
                  <SharedServer id="102" userID="2003" allLibraries="false" owned="true">
                    <Section id="21" key="4" title="Anime" type="show" shared="true"/>
                    <Section id="22" key="5" title="Private" type="movie" shared="false"/>
                  </SharedServer>
                  <SharedServer id="103" userID="2004" owned="1">
                    <Section id="31" key="1" title="Movies" type="movie" shared="0"/>
                  </SharedServer>
                </MediaContainer>
                """.trimIndent()

            PlexTvSharedServersXmlParser.parse(xml) shouldContainExactly
                listOf(
                    MediaUserLibraryAccess(
                        externalUserId = "2002",
                        allLibraries = false,
                        sectionKeys = setOf("1", "3"),
                    ),
                    MediaUserLibraryAccess(
                        externalUserId = "2003",
                        allLibraries = false,
                        sectionKeys = setOf("4"),
                    ),
                    MediaUserLibraryAccess(
                        externalUserId = "2004",
                        allLibraries = false,
                        sectionKeys = emptySet(),
                    ),
                )
        }

        test("allLibraries grants access to every section and clears sectionKeys") {
            val xml =
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <MediaContainer size="2">
                  <SharedServer id="101" userID="3003" allLibraries="1" owned="1" shared="1">
                    <Section id="11" key="1" title="Movies" type="movie" shared="1"/>
                  </SharedServer>
                  <SharedServer id="102" userID="3004" allLibraries="true" owned="1"/>
                </MediaContainer>
                """.trimIndent()

            PlexTvSharedServersXmlParser.parse(xml) shouldContainExactly
                listOf(
                    MediaUserLibraryAccess(externalUserId = "3003", allLibraries = true, sectionKeys = emptySet()),
                    MediaUserLibraryAccess(externalUserId = "3004", allLibraries = true, sectionKeys = emptySet()),
                )
        }

        test("merges duplicate SharedServer entries for the same user") {
            val xml =
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <MediaContainer size="4">
                  <SharedServer userID="2002" allLibraries="0" owned="1">
                    <Section key="1" shared="1"/>
                  </SharedServer>
                  <SharedServer userID="2002" allLibraries="0" owned="1">
                    <Section key="3" shared="1"/>
                  </SharedServer>
                  <SharedServer userID="3003" allLibraries="0" owned="1">
                    <Section key="1" shared="1"/>
                  </SharedServer>
                  <SharedServer userID="3003" allLibraries="1" owned="1"/>
                </MediaContainer>
                """.trimIndent()

            PlexTvSharedServersXmlParser.parse(xml) shouldContainExactly
                listOf(
                    MediaUserLibraryAccess(externalUserId = "2002", allLibraries = false, sectionKeys = setOf("1", "3")),
                    MediaUserLibraryAccess(externalUserId = "3003", allLibraries = true, sectionKeys = emptySet()),
                )
        }

        test("skips unshared or invalid user entries and accepts empty MediaContainer") {
            PlexTvSharedServersXmlParser.parse(PlexFixtures.emptySharedServersXml).shouldBeEmpty()

            val xml =
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <MediaContainer size="3">
                  <SharedServer userID="4004" allLibraries="1" owned="1" shared="0"/>
                  <SharedServer userID="0" allLibraries="1" owned="1" shared="1"/>
                  <SharedServer allLibraries="1" owned="1" shared="1"/>
                </MediaContainer>
                """.trimIndent()

            PlexTvSharedServersXmlParser.parse(xml).shouldBeEmpty()
        }

        test("rejects XXE payloads and unexpected XML root elements") {
            shouldThrow<IllegalArgumentException> {
                PlexTvSharedServersXmlParser.parse(PlexFixtures.xxeSharedServersXml)
            }
            shouldThrow<IllegalArgumentException> {
                PlexTvSharedServersXmlParser.parse("<Response/>")
            }.message shouldBe "Unexpected Plex.tv shared servers XML root element"
        }
    })
