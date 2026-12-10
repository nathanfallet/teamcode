package me.nathanfallet.teamcode.infrastructure.database

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import me.nathanfallet.teamcode.domain.mcp.*
import me.nathanfallet.teamcode.domain.team.*
import me.nathanfallet.teamcode.domain.variants.*
import me.nathanfallet.teamcode.infrastructure.database.tables.*
import me.nathanfallet.teamcode.infrastructure.secrets.CredentialCipher
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.jdbc.*
import org.jetbrains.exposed.v1.migration.jdbc.MigrationUtils
import org.testcontainers.mysql.MySQLContainer
import kotlin.test.*

/** Two independent connection pools stand in for two server replicas sharing one MySQL database. */
class McpOAuthPersistenceTest {
    private val endpoint = "https://crm.example.test/mcp"
    private val origin = McpTokenOrigin("https://auth.example.test", "synthetic-client", McpClientRegistration.PRESET, McpClientAuth.NONE,
        "https://auth.example.test/token", null, endpoint)

    /** An authorization server that only refreshes, slowly, counting how often it was asked. */
    private class SlowRefreshes : McpOAuthPort {
        val refreshes = AtomicInteger()
        override suspend fun discover(endpoint: String) = error("unused")
        override suspend fun register(server: McpAuthorizationServer, redirectUri: String, clientName: String) = error("unused")
        override suspend fun token(tokenEndpoint: String, client: McpOAuthClient, parameters: Map<String, String>): McpTokenResult {
            val count = refreshes.incrementAndGet()
            delay(300)
            return McpTokenResult.Issued(McpOAuthTokens("synthetic-refreshed-access-$count", "synthetic-rotated-refresh-$count", System.currentTimeMillis() + 3_600_000, "crm.read"))
        }
        override suspend fun revoke(revocationEndpoint: String, client: McpOAuthClient, token: String, hint: String) {}
    }

    @Test fun tokensAreEncryptedBoundToTheirAssignmentAndRefreshedOnceAcrossReplicas() = runBlocking {
        MySQLContainer("mysql:8.4").withDatabaseName("teamcode").withTmpFs(mapOf("/var/lib/mysql" to "rw,nosuid,size=1g")).use { container ->
            container.start()
            Database(container.jdbcUrl, container.username, container.password).use { a ->
            Database(container.jdbcUrl, container.username, container.password).use { b ->
                coroutineScope { listOf(a, b).map { async(Dispatchers.IO) { it.migrate() } }.awaitAll() }
                a.query {
                    val drift = MigrationUtils.statementsRequiredForDatabaseMigration(Variants, McpOAuthClients, McpOAuthTokenTable, McpOAuthFlows, withLogs = false)
                    assertEquals(emptyList(), drift, "The reviewed migration matches the Exposed tables")
                }
                val team = SqlTeamService(a)
                val password = team.bootstrap()!!
                team.changePassword(team.login("admin", password, "test").principal, password, "oauth admin replacement password")
                val admin = team.login("admin", "oauth admin replacement password", "test").principal
                val created = team.createMember(admin, "oauth-member", Role.MEMBER)
                team.changePassword(team.login("oauth-member", created.temporaryPassword, "test").principal, created.temporaryPassword, "oauth member replacement password")
                val member = team.login("oauth-member", "oauth member replacement password", "test").principal

                val cipher = CredentialCipher(ByteArray(32) { 23 })
                val variants = SqlVariantService(a, cipher)
                val variant = variants.create(admin, NewVariant(VariantKind.MCP, "crm", "accounts", VariantBinding.PER_MEMBER, endpoint,
                    sharedSecret = SecretValue("synthetic-preset-client-secret"), oauth = McpOAuthSettings(McpOAuthGrant.AUTHORIZATION_CODE, "synthetic-client", "crm.read")))
                assertEquals(McpOAuthSettings(McpOAuthGrant.AUTHORIZATION_CODE, "synthetic-client", "crm.read"), variants.list(admin).single().oauth)
                val assignment = variants.assign(admin, member.member.id, variant.id)
                val key = McpOAuthKey(admin.teamId, variant.id, member.member.id, assignment.assignedAt)
                val storeA = SqlMcpOAuthStore(a, cipher); val storeB = SqlMcpOAuthStore(b, cipher)
                assertEquals("synthetic-preset-client-secret", storeA.clientSecret(admin.teamId, variant.id))

                // Only the member connects their own assignment, and only the assignment the flow started for.
                val expiring = McpOAuthTokens("synthetic-expiring-access", "synthetic-first-refresh", System.currentTimeMillis() + 5_000, "crm.read")
                assertEquals("mcp_oauth_assignment_changed", assertFailsWith<TeamFailure> { storeA.saveTokens(key, admin.member.id, origin, expiring) }.code)
                assertEquals("mcp_oauth_assignment_changed", assertFailsWith<TeamFailure> { storeA.saveTokens(key.copy(assignedAt = key.assignedAt - 1), member.member.id, origin, expiring) }.code)
                storeA.saveTokens(key, member.member.id, origin, expiring)
                val stored = a.query { McpOAuthTokenTable.selectAll().single() }
                assertFalse(stored[McpOAuthTokenTable.credential].contains("synthetic"), "Tokens are encrypted at rest")
                // Another subject of the same variant finds nothing: tokens are per variant and member.
                val other = McpOAuthKey(admin.teamId, variant.id, admin.member.id, 0)
                assertEquals(McpTokenClaim.NotConnected, storeA.claim(other, false, 0, 0, 30_000))

                // Two replicas ask for the token at once while it is about to expire: the authorization server is asked once.
                val port = SlowRefreshes()
                val resolveA = ResolveEffectiveVariantsUseCase(SqlVariantService(a, cipher)); val resolveB = ResolveEffectiveVariantsUseCase(SqlVariantService(b, cipher))
                val serviceA = McpOAuthService(storeA, port, resolveA, "https://teamcode.example.test"); val serviceB = McpOAuthService(storeB, port, resolveB, "https://teamcode.example.test")
                val binding = resolveA(admin.teamId, member.member.id).mcpServers.single().oauth!!
                assertNull(resolveA(admin.teamId, member.member.id).mcpServers.single().credential, "An OAuth server carries no static credential")
                val tokens = coroutineScope { listOf(serviceA, serviceB, serviceA, serviceB).map { async(Dispatchers.IO) { it.token(binding) } }.awaitAll() }
                assertEquals(1, port.refreshes.get())
                assertEquals(setOf("synthetic-refreshed-access-1"), tokens.toSet())
                assertEquals(McpConnectionStates.CONNECTED, storeB.connections(admin.teamId, listOf(key)).values.single().state)

                // A new assignment never inherits the previous one's connection, and replacing the assignment deletes it.
                val reassigned = variants.assign(admin, member.member.id, variant.id)
                assertTrue(storeA.connections(admin.teamId, listOf(key.copy(assignedAt = reassigned.assignedAt))).isEmpty())
                assertTrue(a.query { McpOAuthTokenTable.selectAll().empty() })
                assertEquals(McpTokenClaim.NotConnected, storeA.claim(key.copy(assignedAt = reassigned.assignedAt), false, 0, 0, 30_000))

                // Expired flows are purged; a flow is single-use.
                val flow = McpOAuthFlow("f".repeat(64), member.member.id, key.copy(assignedAt = reassigned.assignedAt), origin, true,
                    "https://teamcode.example.test/dashboard/mcp/oauth/callback", "crm.read", "synthetic-verifier", "b".repeat(64), System.currentTimeMillis() - 1)
                storeA.startFlow(member, flow)
                assertFalse(a.query { McpOAuthFlows.selectAll().single()[McpOAuthFlows.secret] }.contains("synthetic-verifier"))
                assertEquals("synthetic-verifier", storeB.flow(flow.id)!!.verifier)
                storeB.maintain()
                assertNull(storeA.flow(flow.id))
                assertFalse(storeA.consumeFlow(flow.id))
            } }
        }
    }
}
