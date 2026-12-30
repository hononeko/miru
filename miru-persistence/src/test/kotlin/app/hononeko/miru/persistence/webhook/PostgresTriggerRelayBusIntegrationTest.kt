package app.hononeko.miru.persistence.webhook

import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.SharedPostgresContainer
import app.hononeko.miru.webhook.inbound.InboundWebhookTopic
import app.hononeko.miru.webhook.inbound.InboundWebhookTrigger
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import java.sql.DriverManager
import java.util.concurrent.CopyOnWriteArrayList

private fun countRelayListenConnections(
    url: String,
    user: String,
    password: String,
): Int =
    DriverManager.getConnection(url, user, password).use { conn ->
        conn
            .prepareStatement(
                "SELECT count(*) FROM pg_stat_activity " +
                    "WHERE datname = current_database() AND application_name = 'miru-inbound-trigger-relay'",
            ).use { stmt ->
                stmt.executeQuery().use { rs ->
                    rs.next()
                    rs.getInt(1)
                }
            }
    }

private suspend fun awaitRelayCondition(
    timeoutMs: Long = 5_000L,
    predicate: () -> Boolean,
) {
    withTimeout(timeoutMs) {
        while (!predicate()) {
            delay(25L)
        }
    }
}

class PostgresTriggerRelayBusIntegrationTest :
    FunSpec({
        test("relays follower pg_notify triggers to active leader, holds +1 LISTEN connection cluster-wide, and survives failover") {
            val dbName = "miru_inbound_relay_it"
            val pgConfig = SharedPostgresContainer.createDatabaseConfig(dbName, maxPoolSize = 4)
            val handleLeader = DatabaseFactory.createAndMigrate(pgConfig).shouldBeRight()
            val handleFollower = DatabaseFactory.createAndMigrate(pgConfig).shouldBeRight()
            val leaderBus = PostgresTriggerRelayBus.forConfig(pgConfig, handleLeader.dataSource)
            val followerBus = PostgresTriggerRelayBus.forConfig(pgConfig, handleFollower.dataSource)
            val leaderReceived = CopyOnWriteArrayList<InboundWebhookTrigger>()
            val followerReceived = CopyOnWriteArrayList<InboundWebhookTrigger>()

            val removeLeaderListener = leaderBus.addTriggerListener { leaderReceived += it }
            val removeFollowerListener = followerBus.addTriggerListener { followerReceived += it }

            try {
                // Before start: zero dedicated LISTEN connections
                countRelayListenConnections(pgConfig.url, pgConfig.user, pgConfig.password) shouldBe 0

                // Start ONLY leader bus (standby follower never calls start)
                leaderBus.start()
                awaitRelayCondition { leaderBus.isListening }
                countRelayListenConnections(pgConfig.url, pgConfig.user, pgConfig.password) shouldBe 1

                val t1 =
                    InboundWebhookTrigger(
                        endpointId = "11111111-1111-4111-8111-111111111111",
                        topic = InboundWebhookTopic.MEDIA_REQUESTS,
                        sourceType = "seerr",
                        sourceInstanceId = "default",
                        receivedAtMs = 100_000L,
                    )
                val t2 =
                    InboundWebhookTrigger(
                        endpointId = "22222222-2222-4222-8222-222222222222",
                        topic = InboundWebhookTopic.REPORTED_ISSUES,
                        sourceType = null,
                        sourceInstanceId = null,
                        receivedAtMs = 100_500L,
                    )

                // Follower publishes via HikariCP pg_notify -> leader receives both triggers; follower receives none
                followerBus.publish(t1).shouldBeRight()
                followerBus.publish(t2).shouldBeRight()
                awaitRelayCondition { leaderReceived.size == 2 }
                leaderReceived.shouldContainExactly(t1, t2)
                followerReceived shouldBe emptyList()

                // Leader steps down, follower takes over leadership
                leaderBus.stop()
                awaitRelayCondition {
                    countRelayListenConnections(pgConfig.url, pgConfig.user, pgConfig.password) == 0
                }
                followerBus.start()
                awaitRelayCondition { followerBus.isListening }
                countRelayListenConnections(pgConfig.url, pgConfig.user, pgConfig.password) shouldBe 1

                val t3 = t1.copy(receivedAtMs = 200_000L)
                // Former leader (now follower) publishes -> new leader receives
                leaderBus.publish(t3).shouldBeRight()
                awaitRelayCondition { followerReceived.size == 1 }
                followerReceived.shouldContainExactly(t3)

                // Original leader re-acquires leadership (verifies restartability after stop)
                followerBus.stop()
                leaderBus.start()
                awaitRelayCondition { leaderBus.isListening }
                val t4 = t2.copy(receivedAtMs = 300_000L)
                followerBus.publish(t4).shouldBeRight()
                awaitRelayCondition { leaderReceived.size == 3 }
                leaderReceived.last() shouldBe t4
            } finally {
                removeLeaderListener()
                removeFollowerListener()
                leaderBus.close()
                followerBus.close()
                handleLeader.close()
                handleFollower.close()
            }
        }
    })
