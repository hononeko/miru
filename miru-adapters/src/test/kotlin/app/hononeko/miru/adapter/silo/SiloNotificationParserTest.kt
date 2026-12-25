package app.hononeko.miru.adapter.silo

import app.hononeko.miru.adapter.PlaybackState
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf

class SiloNotificationParserTest :
    FunSpec({
        context("control, snapshot, error, and unknown envelopes") {
            test("parses hello, access_changed, subscribed, error, snapshot, and unknown frames") {
                SiloNotificationParser
                    .parse("""{"type":"hello","required_action":"subscribe"}""")
                    .shouldBeRight() shouldBe SiloWsParseResult.Hello(requiresSubscribe = true)
                SiloNotificationParser
                    .parse("""{"type":"hello","required_action":"none"}""")
                    .shouldBeRight() shouldBe SiloWsParseResult.Hello(requiresSubscribe = false)
                SiloNotificationParser
                    .parse("""{"type":"HELLO"}""")
                    .shouldBeRight() shouldBe SiloWsParseResult.Hello(requiresSubscribe = false)

                SiloNotificationParser
                    .parse("""{"type":"access_changed"}""")
                    .shouldBeRight() shouldBe SiloWsParseResult.AccessChanged

                SiloNotificationParser
                    .parse("""{"type":"snapshot","channel":"sessions"}""")
                    .shouldBeRight() shouldBe SiloWsParseResult.SessionsRefreshCue
                SiloNotificationParser
                    .parse("""{"type":"snapshot","channel":"catalog"}""")
                    .shouldBeRight() shouldBe SiloWsParseResult.Ignored
                SiloNotificationParser
                    .parse("""{"type":"snapshot"}""")
                    .shouldBeRight() shouldBe SiloWsParseResult.Ignored

                SiloNotificationParser
                    .parse("""{"type":"error","code":" rate_limit ","message":" slow down "}""")
                    .shouldBeRight() shouldBe SiloWsParseResult.ServerError(code = "rate_limit", message = "slow down")
                SiloNotificationParser
                    .parse("""{"type":"error","code":"   ","message":""}""")
                    .shouldBeRight() shouldBe SiloWsParseResult.ServerError(code = null, message = null)
                SiloNotificationParser
                    .parse("""{"type":"error"}""")
                    .shouldBeRight() shouldBe SiloWsParseResult.ServerError(code = null, message = null)

                SiloNotificationParser
                    .parse("""{"type":"subscribed"}""")
                    .shouldBeRight() shouldBe SiloWsParseResult.Ignored
                SiloNotificationParser
                    .parse("""{"type":"ping"}""")
                    .shouldBeRight() shouldBe SiloWsParseResult.Ignored
                SiloNotificationParser
                    .parse("""{}""")
                    .shouldBeRight() shouldBe SiloWsParseResult.Ignored

                SiloNotificationParser.parse("{not-json").shouldBeLeft()
            }
        }

        context("session lifecycle events") {
            test("parses session.started/resumed/paused/stopped, fallback fields, refresh cues, and malformed payloads") {
                SiloNotificationParser
                    .parse("""{"type":"event","channel":"sessions","event":"sessions.replaced"}""")
                    .shouldBeRight() shouldBe SiloWsParseResult.SessionsRefreshCue

                SiloNotificationParser
                    .parse("""{"type":"event","channel":"sessions","event":"session.unknown","data":{}}""")
                    .shouldBeRight() shouldBe SiloWsParseResult.Ignored

                SiloNotificationParser
                    .parse("""{"type":"event","channel":"other","event":"session.started"}""")
                    .shouldBeRight() shouldBe SiloWsParseResult.Ignored

                // Missing data or missing session_id falls back to SessionsRefreshCue
                SiloNotificationParser
                    .parse("""{"type":"event","channel":"sessions","event":"session.started"}""")
                    .shouldBeRight() shouldBe SiloWsParseResult.SessionsRefreshCue
                SiloNotificationParser
                    .parse(
                        """{"type":"event","channel":"sessions","event":"session.started",""" +
                            """"data":{"session_id":"  ","session":{"session_id":""}}}""",
                    ).shouldBeRight() shouldBe SiloWsParseResult.SessionsRefreshCue

                // Malformed session data returns Left
                SiloNotificationParser
                    .parse("""{"type":"event","channel":"sessions","event":"session.started","data":"not-an-object"}""")
                    .shouldBeLeft()

                // Nested session.session_id fallback + state override + media_file_id fallback + device_id + position
                val resumed =
                    SiloNotificationParser
                        .parse(
                            """{
                            "type":"event",
                            "channel":"sessions",
                            "event":"session.resumed",
                            "data":{
                                "state":"paused",
                                "session":{
                                    "session_id":"nested-s1",
                                    "media_item_id":"   ",
                                    "media_file_id":"file-99",
                                    "position_seconds":42.5,
                                    "device_id":"dev-1"
                                }
                            }
                        }""",
                        ).shouldBeRight()
                        .shouldBeInstanceOf<SiloWsParseResult.SessionLifecycle>()
                resumed.event.sessionKey shouldBe "nested-s1"
                resumed.event.ratingKey shouldBe "file-99"
                resumed.event.state shouldBe PlaybackState.PAUSED
                resumed.event.viewOffsetMs shouldBe 42_500L
                resumed.event.clientIdentifier shouldBe "dev-1"

                // History fallback for stopped session with negative position clamped to 0 and state from event name
                val stopped =
                    SiloNotificationParser
                        .parse(
                            """{
                            "type":"event",
                            "channel":"sessions",
                            "event":"session.stopped",
                            "data":{
                                "session_id":"s2",
                                "state":"unknown-state",
                                "history":{
                                    "media_item_id":"  ",
                                    "media_file_id":"hist-file-7",
                                    "position_seconds":-5.0
                                }
                            }
                        }""",
                        ).shouldBeRight()
                        .shouldBeInstanceOf<SiloWsParseResult.SessionLifecycle>()
                stopped.event.sessionKey shouldBe "s2"
                stopped.event.ratingKey shouldBe "hist-file-7"
                stopped.event.state shouldBe PlaybackState.STOPPED
                stopped.event.viewOffsetMs shouldBe 0L
                stopped.event.clientIdentifier.shouldBeNull()

                // Explicit playing & stopped state overrides and history.media_item_id fallback
                val playing =
                    SiloNotificationParser
                        .parse(
                            """{
                            "type":"event",
                            "channel":"sessions",
                            "event":"session.paused",
                            "data":{
                                "session_id":"s3",
                                "state":"playing",
                                "history":{"media_item_id":"hist-item-3","position_seconds":10.0}
                            }
                        }""",
                        ).shouldBeRight()
                        .shouldBeInstanceOf<SiloWsParseResult.SessionLifecycle>()
                playing.event.state shouldBe PlaybackState.PLAYING
                playing.event.ratingKey shouldBe "hist-item-3"

                val explicitStopped =
                    SiloNotificationParser
                        .parse(
                            """{
                            "type":"event",
                            "channel":"sessions",
                            "event":"session.started",
                            "data":{"session_id":"s4","state":"stopped","session":{"media_item_id":"item-4","device_id":"  "}}
                        }""",
                        ).shouldBeRight()
                        .shouldBeInstanceOf<SiloWsParseResult.SessionLifecycle>()
                explicitStopped.event.state shouldBe PlaybackState.STOPPED
                explicitStopped.event.ratingKey shouldBe "item-4"
                explicitStopped.event.clientIdentifier.shouldBeNull()
            }
        }

        context("catalog events") {
            test("parses catalog.item.changed with contentId, libraryId fallback, blank fields, and malformed data") {
                SiloNotificationParser
                    .parse("""{"type":"event","channel":"catalog","event":"catalog.other","data":{}}""")
                    .shouldBeRight() shouldBe SiloWsParseResult.Ignored
                SiloNotificationParser
                    .parse("""{"type":"event","channel":"catalog","event":"catalog.item.changed"}""")
                    .shouldBeRight() shouldBe SiloWsParseResult.Ignored
                SiloNotificationParser
                    .parse(
                        """{"type":"event","channel":"catalog","event":"catalog.item.changed",""" +
                            """"data":{"content_id":" ","library_id":""}}""",
                    ).shouldBeRight() shouldBe SiloWsParseResult.Ignored
                SiloNotificationParser
                    .parse("""{"type":"event","channel":"catalog","event":"catalog.item.changed","data":"bad"}""")
                    .shouldBeRight() shouldBe SiloWsParseResult.Ignored

                val full =
                    SiloNotificationParser
                        .parse(
                            """{"type":"event","channel":"catalog","event":"catalog.item.changed",""" +
                                """"data":{"content_id":"c-1","library_id":"lib-1","change":"updated"}}""",
                        ).shouldBeRight()
                        .shouldBeInstanceOf<SiloWsParseResult.CatalogChanged>()
                full.event.itemId shouldBe "c-1"
                full.event.sectionId shouldBe "lib-1"
                full.event.metadataState shouldBe "updated"

                val libOnly =
                    SiloNotificationParser
                        .parse(
                            """{"type":"event","channel":"catalog","event":"catalog.item.changed",""" +
                                """"data":{"library_id":"lib-2","change":"  "}}""",
                        ).shouldBeRight()
                        .shouldBeInstanceOf<SiloWsParseResult.CatalogChanged>()
                libOnly.event.itemId shouldBe "lib-2"
                libOnly.event.sectionId shouldBe "lib-2"
                libOnly.event.metadataState.shouldBeNull()
            }
        }
    })
