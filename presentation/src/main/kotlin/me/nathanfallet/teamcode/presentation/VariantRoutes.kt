package me.nathanfallet.teamcode.presentation

import io.ktor.http.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import me.nathanfallet.teamcode.api.models.*
import me.nathanfallet.teamcode.domain.mcp.McpConnection
import me.nathanfallet.teamcode.domain.mcp.McpConnectionStates
import me.nathanfallet.teamcode.domain.mcp.McpOAuthService
import me.nathanfallet.teamcode.domain.team.*
import me.nathanfallet.teamcode.domain.variants.*

private fun Variant.view(connections: Map<Pair<String, String>, McpConnection>? = null) = VariantView(id, kind.name, target, name, binding.name, version, endpoint, config, hasSharedSecret, createdAt, updatedAt,
    transport.wire.takeIf { kind == VariantKind.MCP }, command?.launcher?.wire, command?.pkg, command?.args.orEmpty(), ownerId,
    oauth?.let { McpOAuthView(it.grant.wire, it.clientId, it.scope, it.tokenEndpoint, it.clientAuth?.wire) }, hasClientSecret,
    connections?.let { sharedConnection(it) })
/** A SHARED OAuth variant's single connection state; null for any other variant. */
private fun Variant.sharedConnection(connections: Map<Pair<String, String>, McpConnection>) =
    if (oauth == null || binding != VariantBinding.SHARED) null else connections[id to ""]?.state ?: McpConnectionStates.NEEDS_AUTHORIZATION
/** A PER_MEMBER OAuth assignment's connection state: a stored connection counts only for the assignment it was made for. */
private fun VariantAssignment.connection(memberId: String, perMemberOAuth: Set<String>, connections: Map<Pair<String, String>, McpConnection>) =
    if (variantId !in perMemberOAuth) null
    else connections[variantId to memberId]?.takeIf { it.assignedAt == assignedAt }?.state ?: McpConnectionStates.NEEDS_AUTHORIZATION
private fun VariantTarget.view() = VariantTargetView(kind.name, name)
private fun VariantAssignment.view(connection: String? = null) = VariantAssignmentView(target.kind.name, target.name, variantId, variantName, version, source.name, hasMemberSecret, assignedAt, connection)
private fun MemberVariantAssignments.view(perMemberOAuth: Set<String> = emptySet(), connections: Map<Pair<String, String>, McpConnection> = emptyMap()) =
    MemberVariantAssignmentsView(memberId, username, disabled, assignments.map { it.view(it.connection(memberId, perMemberOAuth, connections)) }, exclusions.map { it.view() })
/** The OAuth block of a create request. */
private fun oauthSettings(view: McpOAuthView?) = view?.let {
    McpOAuthSettings(McpOAuthGrant.parse(it.grant), it.clientId, it.scope, it.tokenEndpoint, it.clientAuth?.let(McpClientAuth::parse))
}
private fun BulkAssignment.view() = BulkAssignmentResponse(assigned, keptDirect, excluded)

private fun kind(value: String) = VariantKind.entries.find { it.name == value } ?: throw TeamFailure("invalid_variant", 400, "Use ENV or MCP.")
private fun binding(value: String) = VariantBinding.entries.find { it.name == value } ?: throw TeamFailure("invalid_variant", 400, "Use SHARED or PER_MEMBER.")
/** JSON: an explicit empty string is refused by validation instead of silently keeping the stored value. */
private fun secret(value: String?) = value?.let(::SecretValue)
/**
 * A bare secret, or a hosted command's secret variables kept in the same envelope: never both, so neither silently wins.
 * An empty object means no variables, as an empty dashboard field does.
 */
private fun secret(value: String?, variables: Map<String, String>?): SecretValue? {
    val entered = variables?.takeIf { it.isNotEmpty() }
    if (value != null && entered != null) throw TeamFailure("invalid_variant", 400, "Send either a secret or secret variables, not both.")
    return entered?.let(StdioEnvironment::encode) ?: secret(value)
}
/** Dashboard variables are one `NAME=value` per line; the value is kept as typed (secrets may hold spaces) and a repeated name is refused. */
private fun variables(text: String?): Map<String, String> {
    val values = linkedMapOf<String, String>()
    for (line in text.orEmpty().lines().map { it.trimEnd('\r') }.filter { it.isNotBlank() }) {
        val separator = line.indexOf('=')
        if (separator <= 0) throw TeamFailure("invalid_variant", 400, "Write variables as one NAME=value per line.")
        val name = line.substring(0, separator).trim()
        if (values.put(name, line.substring(separator + 1)) != null) throw TeamFailure("invalid_variant", 400, "The variable $name is written twice.")
    }
    return values
}
/** Any hosted-command field makes a command, so one sent with the http transport is refused instead of dropped. */
private fun command(launcher: String?, pkg: String?, args: List<String>) =
    if (launcher == null && pkg == null && args.isEmpty()) null else StdioCommand(StdioLauncher.parse(launcher.orEmpty()), pkg.orEmpty(), args)
/** Dashboard arguments are one per line, kept as typed; blank lines are dropped. */
private fun arguments(text: String?) = text.orEmpty().lines().map { it.trimEnd('\r') }.filter { it.isNotBlank() }
private fun Variant.commandLine() = command?.let { listOf(it.launcher.wire, it.pkg).plus(it.args).joinToString(" ") }
/** Dashboard forms submit an empty field when nothing was typed, which means no value. */
private fun formSecret(value: String?) = value?.takeIf { it.isNotEmpty() }?.let(::SecretValue)
private fun Parameters.target() = VariantTarget(kind(this["kind"].orEmpty()), this["target"].orEmpty())
private fun Parameters.required(name: String) = this[name]?.takeIf { it.isNotEmpty() } ?: throw TeamFailure("invalid_variant", 400, "Missing $name.")

/** Dashboard configuration is one `key=value` per line; secrets never belong here. */
private fun config(text: String?): Map<String, String> = text.orEmpty().lines().map { it.trim() }.filter { it.isNotEmpty() }.associate { line ->
    val separator = line.indexOf('=')
    if (separator <= 0) throw TeamFailure("invalid_variant", 400, "Write configuration as one key=value per line.")
    line.substring(0, separator).trim() to line.substring(separator + 1).trim()
}

/**
 * [hostedCommands]: the server has an MCP host, so hosted commands (transport stdio) are served. [oauth]: upstream OAuth
 * is supported, so OAuth variants show their connection states.
 */
internal fun Route.variantRoutes(variants: VariantService, publicOrigin: String, hostedCommands: () -> Boolean = { false }, oauth: McpOAuthService? = null) {
    val origin = publicOrigin.trimEnd('/')
    // One bounded read for the whole team, only when an OAuth variant is shown.
    suspend fun connections(actor: Principal, needed: Boolean): Map<Pair<String, String>, McpConnection>? =
        if (oauth == null || !needed) null else oauth.teamConnections(actor)
    get("/api/v1/variants") {
        val all = variants.list(call.principal)
        val connections = connections(call.principal, all.any { it.oauth != null })
        call.respond(all.map { it.view(connections) })
    }
    post("/api/v1/variants") {
        val input = call.jsonBody<CreateVariantRequest>()
        val created = variants.create(call.principal, NewVariant(kind(input.kind), input.target, input.name, binding(input.binding), input.endpoint, input.config,
            secret(input.secret, input.secretVariables), McpTransport.parse(input.transport), command(input.launcher, input.pkg, input.args), oauthSettings(input.oauth)))
        call.respond(HttpStatusCode.Created, created.view())
    }
    patch("/api/v1/variants/{id}") {
        val input = call.jsonBody<UpdateVariantRequest>()
        call.respond(variants.update(call.principal, call.parameters["id"]!!, VariantUpdate(input.expectedVersion, input.name, input.config, secret(input.secret, input.secretVariables), input.clearSecret)).view())
    }
    delete("/api/v1/variants/{id}") { variants.delete(call.principal, call.parameters["id"]!!); call.respond(HttpStatusCode.NoContent) }
    get("/api/v1/variants/personal") { call.respond(variants.personal(call.principal).map { it.view() }) }
    post("/api/v1/variants/{id}/promote") { call.respond(variants.promote(call.principal, call.parameters["id"]!!).view()) }

    // A member's own environment values and remote MCP servers: assigned to them alone, interactive login only.
    get("/api/v1/me/variants") { call.respond(variants.mine(call.principal).map { it.view() }) }
    post("/api/v1/me/variants") {
        val input = call.jsonBody<CreateVariantRequest>()
        val created = variants.createPersonal(call.principal, NewVariant(kind(input.kind), input.target, input.name, binding(input.binding), input.endpoint, input.config,
            secret(input.secret, input.secretVariables), McpTransport.parse(input.transport), command(input.launcher, input.pkg, input.args), oauthSettings(input.oauth)))
        call.respond(HttpStatusCode.Created, created.view())
    }
    patch("/api/v1/me/variants/{id}") {
        val input = call.jsonBody<UpdateVariantRequest>()
        call.respond(variants.updatePersonal(call.principal, call.parameters["id"]!!, VariantUpdate(input.expectedVersion, input.name, input.config, secret(input.secret, input.secretVariables), input.clearSecret)).view())
    }
    delete("/api/v1/me/variants/{id}") { variants.deletePersonal(call.principal, call.parameters["id"]!!); call.respond(HttpStatusCode.NoContent) }
    post("/api/v1/variants/{id}/bulk-assign") { call.respond(variants.bulkAssign(call.principal, call.parameters["id"]!!).view()) }
    // Personal variants are SHARED: only team variants can be PER_MEMBER, so the team list names every per-member OAuth one.
    suspend fun perMemberOAuth(actor: Principal) = if (oauth == null) emptySet() else
        variants.list(actor).filter { it.oauth != null && it.binding == VariantBinding.PER_MEMBER }.map { it.id }.toSet()
    get("/api/v1/variant-assignments") {
        val perMember = perMemberOAuth(call.principal)
        val connections = connections(call.principal, perMember.isNotEmpty()).orEmpty()
        call.respond(variants.assignments(call.principal).map { it.view(perMember, connections) })
    }
    get("/api/v1/members/{memberId}/variants") {
        val perMember = perMemberOAuth(call.principal)
        val connections = connections(call.principal, perMember.isNotEmpty()).orEmpty()
        call.respond(variants.assignments(call.principal, call.parameters["memberId"]!!).single().view(perMember, connections))
    }
    put("/api/v1/members/{memberId}/variants") {
        val input = call.jsonBody<AssignVariantRequest>()
        call.respond(variants.assign(call.principal, call.parameters["memberId"]!!, input.variantId, secret(input.memberSecret, input.memberSecretVariables)).view())
    }
    delete("/api/v1/members/{memberId}/variants/{kind}/{target}") {
        variants.unassign(call.principal, call.parameters["memberId"]!!, call.parameters.target())
        call.respond(HttpStatusCode.NoContent)
    }
    put("/api/v1/members/{memberId}/variant-exclusions") {
        val input = call.jsonBody<VariantTargetView>()
        variants.exclude(call.principal, call.parameters["memberId"]!!, VariantTarget(kind(input.kind), input.target))
        call.respond(HttpStatusCode.NoContent)
    }
    delete("/api/v1/members/{memberId}/variant-exclusions/{kind}/{target}") {
        variants.include(call.principal, call.parameters["memberId"]!!, call.parameters.target())
        call.respond(HttpStatusCode.NoContent)
    }

    get("/dashboard/variants") {
        val actor = call.principal
        val all = variants.list(actor)
        val members = variants.assignments(actor)
        val connections = connections(actor, all.any { it.oauth != null }).orEmpty()
        val perMember = all.filter { it.oauth != null && it.binding == VariantBinding.PER_MEMBER }.map { it.id }.toSet()
        val action = { path: String, label: String, fields: String -> """<form method="post" action="/dashboard/variants/$path">${csrf(actor)}$fields<button>${escape(label)}</button></form>""" }
        val hidden = { name: String, value: String -> """<input type="hidden" name="$name" value="${escape(value)}">""" }
        val rows = all.joinToString("") { variant ->
            val details = listOfNotNull(variant.endpoint, variant.commandLine()?.let { "hosted command: $it" },
                when {
                    variant.transport != McpTransport.STDIO -> null
                    !hostedCommands() -> "not served: this server has no MCP host (Helm: mcp.enabled)"
                    variant.binding == VariantBinding.SHARED -> "one process shared by every assigned member"
                    else -> "one process per member"
                },
                variant.config.entries.joinToString(", ") { "${it.key}=${it.value}" }.takeIf { it.isNotEmpty() },
                if (variant.binding == VariantBinding.SHARED && variant.hasSharedSecret) "shared secret stored" else null,
                variant.oauth?.let { o ->
                    listOfNotNull(when {
                        o.grant == McpOAuthGrant.CLIENT_CREDENTIALS -> "OAuth service account"
                        variant.binding == VariantBinding.PER_MEMBER -> "OAuth: each member signs in"
                        else -> "OAuth: an administrator signs in once"
                    }, o.clientId?.let { "client $it" }, o.scope?.let { "scope $it" }, if (variant.hasClientSecret) "client secret stored" else null).joinToString(", ")
                },
                if (variant.binding == VariantBinding.PER_MEMBER && variant.oauth == null) "value set per member" else null)
            val connection = if (oauth == null) "" else variant.sharedConnection(connections)?.let { state ->
                val label = if (state == McpConnectionStates.CONNECTED) "Reconnect" else "Connect"
                "<br>" + stateChip(state) + """<form method="post" action="${McpOAuthService.CONNECTIONS_PATH}/connect">${csrf(actor)}${hidden("variantId", variant.id)}<button>$label</button></form>"""
            }.orEmpty()
            """<tr><td>${variant.kind}<br><code>${escape(variant.target)}</code></td><td>${escape(variant.name)}<br><small>v${variant.version} · ${variant.binding.name.lowercase()}</small></td><td><small>${escape(details.joinToString(" · "))}</small>$connection</td><td>""" +
                (if (variant.binding == VariantBinding.SHARED) action("${escape(variant.id)}/bulk-assign", "Assign to all members", "") else "") +
                action("${escape(variant.id)}/delete", "Delete", "") + "</td></tr>"
        }
        val memberOptions = members.joinToString("") { """<option value="${escape(it.memberId)}">${escape(it.username)}</option>""" }
        val variantOptions = all.joinToString("") { """<option value="${escape(it.id)}">${it.kind} ${escape(it.target)}: ${escape(it.name)}</option>""" }
        val effective = members.joinToString("") { member ->
            val assigned = member.assignments.joinToString("") { assignment ->
                val state = if (oauth == null) null else assignment.connection(member.memberId, perMember, connections)
                """<div>${assignment.target.kind} <code>${escape(assignment.target.name)}</code> → ${escape(assignment.variantName)} <small>v${assignment.version} · ${assignment.source.name.lowercase()}</small>${state?.let { " " + stateChip(it) }.orEmpty()}""" +
                    action("unassign", "Remove", hidden("member", member.memberId) + hidden("kind", assignment.target.kind.name) + hidden("target", assignment.target.name)) + "</div>"
            }
            val excluded = member.exclusions.joinToString("") { target ->
                """<div>${target.kind} <code>${escape(target.name)}</code> excluded""" +
                    action("include", "Remove exclusion", hidden("member", member.memberId) + hidden("kind", target.kind.name) + hidden("target", target.name)) + "</div>"
            }
            """<tr><td>${escape(member.username)}${if (member.disabled) " <small>Disabled: receives nothing</small>" else ""}</td><td>${assigned.ifEmpty { "<small>Nothing assigned</small>" }}</td><td>$excluded</td></tr>"""
        }
        val kinds = """<select name="kind"><option value="ENV">Environment variable</option><option value="MCP">MCP server</option></select>"""
        call.respondText(call.page("Environment and MCP variants", """<div class="notice"><strong>What is a variant?</strong>
<p>A variant is a named value that the team shares through TeamCode instead of pasting it into each machine. There are two types: an <strong>environment variable</strong> (a name such as <code>GITHUB_TOKEN</code> and its value) and an <strong>MCP server</strong> (a name such as <code>linear</code>, an HTTPS endpoint and an optional credential). Several variants can exist for the same name, for example one per organisation.</p>
<p><strong>Who receives it.</strong> Nobody, until you assign it: pick a variant for one member, or assign a shared one to every current member at once. A member has at most one variant per name, and an exclusion always wins over an assignment.</p>
<p><strong>Where it reaches a session.</strong> An environment variable is set in the member's cloud sessions each time one is prepared or resumed. An MCP server is offered to the member's agents at <code>/mcp/&lt;name&gt;</code> on this TeamCode server, which calls the real endpoint with the stored credential, so agents never see it. Secret values are encrypted, write-only and never shown again; endpoints and configuration are visible to administrators.</p></div>
<table><thead><tr><th>Target</th><th>Variant</th><th>Details</th><th>Manage</th></tr></thead><tbody>$rows</tbody></table>${if (all.isEmpty()) "<div class='empty'><strong>No variants yet.</strong></div>" else ""}
<h2>Effective assignments</h2><table><thead><tr><th>Member</th><th>Receives</th><th>Exclusions</th></tr></thead><tbody>$effective</tbody></table>
<h2>Create a variant</h2><form method="post" action="/dashboard/variants" class="variant-form">${csrf(actor)}<fieldset><legend>Type</legend><label class="choice"><input type="radio" name="kind" value="ENV" checked><span><strong>Environment variable</strong><span class="hint">A named value set in the member's sessions, such as an API token.</span></span></label><label class="choice"><input type="radio" name="kind" value="MCP"><span><strong>MCP server</strong><span class="hint">A remote tool server that agents reach through TeamCode, such as an issue tracker.</span></span></label></fieldset><label class="only-env">Variable name <input name="env_target" maxlength="128" placeholder="GITHUB_TOKEN" pattern="[A-Z_][A-Z0-9_]*" autocomplete="off"><span class="hint">Uppercase letters, digits and underscores. Names the runtime reserves, such as <code>PATH</code> or <code>ANTHROPIC_*</code>, are refused.</span></label><label class="only-mcp">Server name <input name="mcp_target" maxlength="64" placeholder="linear" pattern="[a-z0-9][a-z0-9._\-]*" autocomplete="off"><span class="hint">Lowercase letters, digits, dots, dashes and underscores. Agents reach it at <code>/mcp/&lt;name&gt;</code>.</span></label><label>Variant name <input name="name" maxlength="120" required placeholder="Acme organisation"><span class="hint">Tells variants for the same name apart when assigning, such as <code>acme</code> and <code>personal</code>.</span></label><fieldset><legend>Who provides the value</legend><label class="choice"><input type="radio" name="binding" value="SHARED" checked><span><strong>One value for everyone assigned</strong><span class="hint only-env">You enter the value once below; every assigned member gets the same one.</span><span class="hint only-mcp">You enter one credential below, if the server needs one; every assigned member uses it.</span></span></label><label class="choice"><input type="radio" name="binding" value="PER_MEMBER"><span><strong>Each member has their own</strong><span class="hint only-env">Nothing is stored here: you enter each member's own value when you assign the variant to them.</span><span class="hint only-mcp">Nothing is stored here: you enter each member's own credential when you assign the variant to them.</span></span></label></fieldset><fieldset class="only-mcp"><legend>How agents reach it</legend><label class="choice"><input type="radio" name="transport" value="http" checked><span><strong>Remote server (HTTPS)</strong><span class="hint">TeamCode calls the server's HTTPS endpoint.</span></span></label><label class="choice"><input type="radio" name="transport" value="stdio"><span><strong>Hosted command</strong><span class="hint">TeamCode's MCP host runs a pinned npm or PyPI package and agents reach it at the same <code>/mcp/&lt;name&gt;</code>. It needs the server's MCP host (Helm <code>mcp.enabled</code>, on by default): without it, creating one is refused and an existing one is not served.</span></span></label></fieldset><label class="only-mcp only-stdio">Launcher <select name="launcher"><option value="npm">npm (npx)</option><option value="pypi">PyPI (uvx)</option></select></label><label class="only-mcp only-stdio">Package <input name="package" maxlength="256" placeholder="@modelcontextprotocol/server-everything@2025.9.25" autocomplete="off" spellcheck="false"><span class="hint">Exact version only: <code>name@1.2.3</code> on npm, <code>name==1.2.3</code> on PyPI, no range, tag or URL. It cannot be changed later.</span></label><label class="only-mcp only-stdio">Arguments (optional) <textarea name="args" rows="3" placeholder="--read-only&#10;--token=${'$'}{API_TOKEN}" spellcheck="false"></textarea><span class="hint">One per line, up to 32, passed as they are without a shell. <code>${'$'}{NAME}</code> is replaced by the secret variable NAME. Visible to administrators and fixed after creation: never type a credential here, reference a secret variable instead.</span></label><label class="only-mcp only-stdio">Variables (optional) <textarea name="variables" rows="2" placeholder="API_URL=https://api.example.com" spellcheck="false"></textarea><span class="hint">One <code>NAME=value</code> per line, visible to administrators. They decide where the secrets go, so they cannot be changed later. Names the runtime or the launcher reserve (<code>PATH</code>, <code>NODE_*</code>, <code>PYTHON*</code>, <code>NPM_CONFIG_*</code>, <code>UV_*</code>...) are refused.</span></label><label class="only-mcp only-stdio only-shared">Secret variables (optional) <textarea name="secret_variables" rows="2" placeholder="API_TOKEN=..." autocomplete="off" spellcheck="false"></textarea><span class="hint">One <code>NAME=value</code> per line, up to 16, each value at least 8 characters. Encrypted and never shown again. With one value for everyone, assigned members share one process: whatever the server keeps in memory, they all see.</span></label><label class="only-mcp only-http">Endpoint <input name="endpoint" maxlength="2048" placeholder="https://mcp.example.com/mcp" type="url" autocomplete="off"><span class="hint">An HTTPS address, without credentials in it. It cannot be changed later: create another variant to point elsewhere.</span></label><label class="only-mcp only-http">Configuration (optional) <textarea name="config" rows="3" placeholder="workspace=acme&#10;region=eu"></textarea><span class="hint">One <code>key=value</code> per line, up to 32. Visible to administrators: never put a credential here.</span></label><label class="only-env only-shared">Value <input name="secret_env" type="password" autocomplete="off" placeholder="ghp_..."><span class="hint">Required. Encrypted and never shown again; to change it later, use the API.</span></label><label class="only-mcp only-http only-shared">Credential (optional) <input name="secret_mcp" type="password" autocomplete="off"><span class="hint">Sent to the server as a bearer token. Leave empty for a server without authentication, or one that uses OAuth below.</span></label><fieldset class="only-mcp only-http"><legend>OAuth (optional)</legend><label>Sign-in <select name="oauth"><option value="">No OAuth</option><option value="authorization_code">People sign in to their account (authorization code)</option><option value="client_credentials">A service account (client credentials, one value for everyone)</option></select><span class="hint">For servers that ask for an OAuth sign-in. With one value for everyone, an administrator signs in once; with each member's own, every member connects their account on <a href="${McpOAuthService.CONNECTIONS_PATH}">MCP connections</a>. TeamCode finds the authorization server from the MCP server itself.</span></label><label>Client ID (optional for sign-in) <input name="oauth_client_id" maxlength="2048" autocomplete="off" spellcheck="false"><span class="hint">Only when the authorization server asks you to register a client: use <code>${escape(oauth?.callbackUrl ?: "")}</code> as its redirect URI. Without one, TeamCode registers itself.</span></label><label>Client secret (optional) <input name="oauth_client_secret" type="password" autocomplete="off"><span class="hint">The secret of that client; required for a service account. Encrypted, never sent to the MCP server.</span></label><label>Scopes (optional) <input name="oauth_scope" maxlength="1024" autocomplete="off" spellcheck="false" placeholder="read write"><span class="hint">Space-separated. By default, the scopes the server asks for.</span></label><label>Token URL (service account, optional) <input name="oauth_token_endpoint" maxlength="2048" type="url" autocomplete="off"><span class="hint">Only for a server that publishes no OAuth metadata.</span></label></fieldset><button>Create variant</button></form>
<h2>Assign a variant</h2><form method="post" action="/dashboard/variants/assign">${csrf(actor)}<label>Member <select name="member">$memberOptions</select></label><label>Variant <select name="variant">$variantOptions</select></label><label>Member value or delegated credential (per-member variants only) <input name="secret" type="password" autocomplete="off"></label><label>Member secret variables (per-member hosted commands only) <textarea name="secret_variables" rows="2" autocomplete="off" spellcheck="false" placeholder="API_TOKEN=..."></textarea><span class="hint">One <code>NAME=value</code> per line, holding every <code>${'$'}{NAME}</code> of the command's arguments.</span></label><button>Assign</button></form>
<h2>Exclude a member</h2><form method="post" action="/dashboard/variants/exclude">${csrf(actor)}<label>Member <select name="member">$memberOptions</select></label><label>Type $kinds</label><label>Variable or server name <input name="target" maxlength="128" required placeholder="GITHUB_TOKEN or linear"><span class="hint">The member then receives nothing for this name, and bulk assignment skips them, until you remove the exclusion.</span></label><button>Exclude</button></form>"""), ContentType.Text.Html)
    }
    post("/dashboard/variants") {
        val input = call.form(origin)
        // The form shows the fields of the selected type only, but a browser still submits the hidden ones: read just the selected type's.
        val kind = kind(input.required("kind"))
        val binding = binding(input.required("binding"))
        val mcp = kind == VariantKind.MCP
        val suffix = if (mcp) "mcp" else "env"
        val target = input["${suffix}_target"]?.takeIf { it.isNotEmpty() } ?: input["target"]?.takeIf { it.isNotEmpty() }
            ?: throw TeamFailure("invalid_variant", 400, if (mcp) "Enter the MCP server name." else "Enter the environment variable name.")
        val transport = if (mcp) McpTransport.parse(input["transport"]?.takeIf { it.isNotEmpty() } ?: McpTransport.HTTP.wire) else McpTransport.HTTP
        val hosted = transport == McpTransport.STDIO
        // The same goes for the fields of the other transport: a hosted command reads only its own.
        val endpoint = if (mcp && !hosted) input["endpoint"]?.takeIf { it.isNotBlank() } else null
        val command = if (hosted) StdioCommand(StdioLauncher.parse(input.required("launcher")), input.required("package"), arguments(input["args"])) else null
        val configuration = when { hosted -> variables(input["variables"]); mcp -> config(input["config"]); else -> emptyMap() }
        val oauthSettings = (if (mcp && !hosted) input["oauth"]?.takeIf { it.isNotEmpty() } else null)?.let { grant ->
            fun field(name: String) = input[name]?.trim()?.takeIf { it.isNotEmpty() }
            McpOAuthSettings(McpOAuthGrant.parse(grant), field("oauth_client_id"), field("oauth_scope"), field("oauth_token_endpoint"))
        }
        if (oauthSettings != null && formSecret(input["secret_mcp"]) != null)
            throw TeamFailure("invalid_variant", 400, "An OAuth server receives its token from the sign-in: leave the credential empty and enter a client secret in the OAuth fields if it has one.")
        // A per-member variant stores no value of its own, so a value left in the hidden field is dropped instead of refused.
        val secret = when {
            // An OAuth variant's secret is its client secret, whatever the binding.
            oauthSettings != null -> formSecret(input["oauth_client_secret"])
            binding != VariantBinding.SHARED -> null
            hosted -> variables(input["secret_variables"]).takeIf { it.isNotEmpty() }?.let(StdioEnvironment::encode)
            else -> formSecret(input["secret_$suffix"] ?: input["secret"])
        }
        variants.create(call.principal, NewVariant(kind, target, input.required("name"), binding, endpoint, configuration, secret, transport, command, oauthSettings))
        call.respondRedirect("/dashboard/variants")
    }
    post("/dashboard/variants/{id}/bulk-assign") { call.form(origin); variants.bulkAssign(call.principal, call.parameters["id"]!!); call.respondRedirect("/dashboard/variants") }
    post("/dashboard/variants/{id}/delete") { call.form(origin); variants.delete(call.principal, call.parameters["id"]!!); call.respondRedirect("/dashboard/variants") }
    post("/dashboard/variants/assign") {
        val input = call.form(origin)
        val memberVariables = variables(input["secret_variables"]).takeIf { it.isNotEmpty() }
        val single = formSecret(input["secret"])
        if (memberVariables != null && single != null) throw TeamFailure("invalid_variant", 400, "Enter either a member value or member secret variables, not both.")
        variants.assign(call.principal, input.required("member"), input.required("variant"), memberVariables?.let(StdioEnvironment::encode) ?: single)
        call.respondRedirect("/dashboard/variants")
    }
    post("/dashboard/variants/unassign") {
        val input = call.form(origin)
        variants.unassign(call.principal, input.required("member"), input.target())
        call.respondRedirect("/dashboard/variants")
    }
    post("/dashboard/variants/exclude") {
        val input = call.form(origin)
        variants.exclude(call.principal, input.required("member"), input.target())
        call.respondRedirect("/dashboard/variants")
    }
    post("/dashboard/variants/include") {
        val input = call.form(origin)
        variants.include(call.principal, input.required("member"), input.target())
        call.respondRedirect("/dashboard/variants")
    }
}

/** The caller's own environment variables, with values, for `teamcode run`; see [ResolveOwnEnvironmentUseCase]. */
internal const val ENVIRONMENT_PATH = "/api/v1/environment"

internal fun Route.environmentRoutes(environment: ResolveOwnEnvironmentUseCase) {
    get(ENVIRONMENT_PATH) {
        val resolved = environment(call.principal)
        // Secrets in the body: the gateway's `Cache-Control: no-store` keeps intermediaries from storing a copy.
        call.respond(EnvironmentVariablesView(resolved.values, resolved.unavailable))
    }
}
