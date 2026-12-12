# OAuth for upstream MCP servers

This page is the design note for OAuth between the [MCP gateway](mcp-gateway.md) and the upstream HTTPS MCP servers it relays. Before it, an MCP variant could only send a fixed credential (a bearer token or a named header): a server that requires OAuth (a browser sign-in, tokens that expire within hours, refresh tokens) was unusable, and an expired token stayed a `401` until an administrator replaced it.

The gateway is an **OAuth client** of each upstream server, following the [MCP authorization specification](https://modelcontextprotocol.io/specification/2026-07-28/basic/authorization) (revision 2026-07-28, the latest; checked against [2025-11-25](https://modelcontextprotocol.io/specification/2025-11-25/basic/authorization) and [2025-06-18](https://modelcontextprotocol.io/specification/2025-06-18/basic/authorization)), its [security considerations](https://modelcontextprotocol.io/specification/2026-07-28/basic/authorization/security-considerations), the [security best practices](https://modelcontextprotocol.io/docs/2026-07-28/tutorials/security/security_best_practices) and, for service accounts, the [OAuth client credentials extension](https://github.com/modelcontextprotocol/ext-auth/blob/main/specification/stable/oauth-client-credentials/2026-07-28/oauth-client-credentials.mdx). Agents are unchanged: they still reach `/mcp/<server>` with their TeamCode credential, and never see an upstream token.

## What is supported

| Capability | State |
| --- | --- |
| Authorization code with PKCE (`S256`), `state`, `resource` and `iss` validation, from the dashboard, with a redirect back to TeamCode | Done |
| Discovery: the upstream's `401` `WWW-Authenticate` (`resource_metadata`, `scope`), then the well-known protected resource metadata (RFC 9728), then authorization server metadata (RFC 8414, then OpenID Connect discovery) | Done |
| Client identity: an administrator's client ID (and secret), else a client ID metadata document served by TeamCode, else dynamic client registration (RFC 7591) | Done |
| `SHARED` variant: an administrator connects it once; `PER_MEMBER` variant: each member connects their own account | Done |
| Personal MCP servers with OAuth: their owner connects them | Done |
| Tokens and refresh tokens encrypted at rest, never returned, logged or journaled, scrubbed from upstream answers | Done |
| Refresh before expiry, serialized across replicas; on an upstream `401`, one refresh and one retry | Done |
| Step-up: a `403` `insufficient_scope` records the scopes to request at the next connection | Done |
| Disconnect (member or administrator), with best-effort revocation at the authorization server (RFC 7009) | Done |
| Tokens dropped when the assignment changes (unassignment, replacement, exclusion, variant deletion) | Done, locally: the authorization server is not told |
| Client credentials grant for service accounts (client secret, `client_secret_basic` or `client_secret_post`) | Done |
| Connection state on the dashboard (variants page, assignments, `/dashboard/mcp/connections`), in `GET /api/v1/variants`, `GET /api/v1/variant-assignments` and `GET /api/v1/mcp/servers` | Done |
| A clear error with the URL to open when authorization is missing: a tool error on `tools/call`, a JSON-RPC error on `tools/list` | Done |
| `private_key_jwt` client authentication, JWT assertions, enterprise-managed authorization, token exchange | Not supported |
| A CLI command to connect a server (`teamcode mcp connect`) | Not supported: connecting happens in the browser |

## Model

An HTTPS MCP variant gains an optional `oauth` block, fixed at creation like the endpoint (a different authorization setup is a new variant):

| Field | Meaning |
| --- | --- |
| `grant` | `authorization_code` (a person signs in) or `client_credentials` (a service account, no browser) |
| `clientId` | Optional for `authorization_code` (a client the administrator registered with the authorization server); required for `client_credentials` |
| `scope` | Optional space-separated scopes to request instead of the ones the server advertises |
| `tokenEndpoint` | `client_credentials` only, optional: the token URL, for a server that publishes no metadata. Discovered otherwise |
| `clientAuth` | Optional: `client_secret_basic`, `client_secret_post` or `none`. Chosen from the authorization server's metadata otherwise |

The variant's `secret` is then the **client secret** (optional for `authorization_code`, required for `client_credentials`). It is not stored in `shared_secret` but in the new `variants.oauth_secret` envelope (AES-256-GCM, context `variant-oauth:<team>:<variant>`): a replica of an older version reads an OAuth variant as an HTTPS variant without a credential, so during a rolling upgrade or after a rollback it can never send the client secret to the MCP server as a bearer token. `credentialHeader` is refused on an OAuth variant (tokens always go in `Authorization: Bearer`, as the specification requires), and so is a member value at assignment: a `PER_MEMBER` OAuth variant is assigned without one, and the member connects afterwards. `client_credentials` is `SHARED` only.

### Tables (one migration, `V20261210120000__ADD_MCP_OAUTH.sql`)

- `variants`: two nullable columns, `oauth` (the JSON block above) and `oauth_secret` (the client secret envelope). An `oauth` value this version cannot read withholds only that server, as an unknown transport already does.
- `mcp_oauth_clients`, one row per variant: the client TeamCode uses with the variant's authorization server, keyed by that server's `issuer` (the specification's [authorization server binding](https://modelcontextprotocol.io/specification/2026-07-28/basic/authorization/client-registration#authorization-server-binding)): how it was obtained (`preset` for the administrator's client ID, `dynamic` for a registration), the client ID, a registered client secret (envelope, context `mcp-oauth-client:<team>:<variant>`) and the authentication method. When discovery later names another issuer, a registered client is registered again; an administrator's client ID is refused with `409 mcp_oauth_server_changed` (create another variant).
- `mcp_oauth_tokens`, one row per variant and subject (the member for `PER_MEMBER`, empty for `SHARED`, as `mcp_stdio_states` does): the access and refresh tokens in one envelope (context `mcp-oauth-token:<team>:<variant>:<subject>`), the issuer, client, token and revocation endpoints and `resource` they were issued for, granted and still-required scopes, expiry, state (`connected`, `expired`, `failed`), the last failure code, and the refresh fence (`token_version`, `refresh_pending`, `refresh_started_at`) copied from GitHub links. A `PER_MEMBER` row also keeps the assignment time it was made for: a token is used only while the member's assignment is that same one.
- `mcp_oauth_flows`, pending authorizations: the SHA-256 of `state` as key, the member who started it, the variant and subject, the assignment time, the recorded issuer and whether it advertises `iss`, token endpoint, `resource`, client, redirect URI and scopes, the PKCE verifier (envelope, context `mcp-oauth-flow:<id>:<member>`), the SHA-256 of a browser nonce, and an expiry ten minutes later. One pending flow per member and variant; expired ones are purged by the scheduled maintenance.

All three tables cascade on variant deletion. Every read is by primary key, except the dashboard's (one indexed read per page on `team_id`, bounded).

## Endpoints

| Path | Who | Purpose |
| --- | --- | --- |
| `GET /dashboard/mcp/connections` | Any interactive member | The caller's OAuth servers and, for administrators, every `SHARED` OAuth variant: state, granted scopes, expiry, **Connect** / **Reconnect** / **Disconnect** |
| `POST /dashboard/mcp/connections/connect` | Member (own `PER_MEMBER` assignment or own personal server), administrator (`SHARED` team variant) | Starts the flow (CSRF form). Shows the authorization server's host and a **Continue** link, like the GitHub link page (the dashboard's `form-action 'self'` forbids a redirect after a form). For `client_credentials`, fetches a token at once instead |
| `POST /dashboard/mcp/connections/disconnect` | The same | Deletes the tokens and revokes the refresh token (or access token) at the authorization server, best effort |
| `GET /dashboard/mcp/oauth/callback` | Public, like the GitHub callback | The redirect URI. Accepted only with the single-use `state` and the browser cookie of the browser that started the flow |
| `GET /oauth/mcp/client.json` | Public | TeamCode's [client ID metadata document](https://modelcontextprotocol.io/specification/2026-07-28/basic/authorization/client-registration#client-id-metadata-documents): `client_id` (its own URL), `client_name`, `redirect_uris` (the callback only), `grant_types`, `response_types`, `token_endpoint_auth_method: none` |

API fields: `oauth` on `POST /api/v1/variants` and `/api/v1/me/variants` and in `VariantView` (with `hasClientSecret`); `connection` in `VariantView` (`SHARED` OAuth variants) and `VariantAssignmentView` (`PER_MEMBER` ones); `authorization` and `authorizeUrl` in `McpServerView`.

## Flows

**Authorization code** (a member or an administrator clicks **Connect**):

1. TeamCode checks who may connect: a `PER_MEMBER` variant by the assigned member for themselves, a `SHARED` team variant by an interactive administrator, a personal server by its owner.
2. **Discovery** (no transaction held): an unauthenticated `initialize` to the endpoint; a `401` with `WWW-Authenticate: Bearer` gives `resource_metadata` and `scope`. Without it, `/.well-known/oauth-protected-resource/<path>` then `/.well-known/oauth-protected-resource` ([discovery requirements](https://modelcontextprotocol.io/specification/2026-07-28/basic/authorization/authorization-server-discovery#protected-resource-metadata-discovery-requirements)). The metadata's `resource` must be the endpoint or a path prefix of it on the same origin; its first `authorization_servers` entry is used. The authorization server metadata is read from `/.well-known/oauth-authorization-server<path>`, `/.well-known/openid-configuration<path>`, then `<issuer>/.well-known/openid-configuration`, in this order, and refused unless its `issuer` is identical to the one used to build the URL.
3. **PKCE check**: `code_challenge_methods_supported` must contain `S256`, otherwise the connection is refused (`mcp_oauth_no_pkce`).
4. **Client**, in the specification's priority order: the administrator's client ID; else TeamCode's client ID metadata document when the server says `client_id_metadata_document_supported` and TeamCode's public URL is HTTPS; else dynamic registration at `registration_endpoint` (`application_type: web`, the callback as only redirect URI, `token_endpoint_auth_method: none`), stored per issuer; else `409 mcp_oauth_client_required` (the administrator registers a client and creates the variant with its ID).
5. **Scopes**: the variant's `scope`; else the challenge's `scope`; else the resource metadata's `scopes_supported`; else none. Scopes a `403 insufficient_scope` asked for since are added (step-up), and `offline_access` when the authorization server lists it, to obtain a refresh token.
6. TeamCode stores the flow, sets a `Lax` browser cookie scoped to the callback path holding a random nonce, and shows the authorization URL: `response_type=code`, `client_id`, `redirect_uri`, `scope`, `state`, `code_challenge`, `code_challenge_method=S256`, `resource`.
7. **Callback**: the flow is found by the SHA-256 of `state`, the browser nonce must match, then the row is deleted (a second use finds nothing). `iss` is checked against the recorded issuer as [RFC 9207 requires](https://modelcontextprotocol.io/specification/2026-07-28/basic/authorization#authorization-response-validation) (refused when the server advertises `iss` and it is missing, or when it differs); only then are `error` and `code` read. The code is exchanged with `code_verifier`, `redirect_uri`, `resource` and the client's authentication.
8. Under the team lock, TeamCode checks the assignment is still the one the flow started from (same variant and assignment time for a member, still an administrator for a `SHARED` team variant, still the owner of a personal one), replaces the subject's tokens and journals `mcp.oauth.connected`. A token issued for an assignment that changed meanwhile is revoked instead.

**Use** (every gateway operation on an OAuth server): the access token is read with a claim, as GitHub links do: a token valid for at least another minute is used; otherwise the replica that commits `refresh_pending` refreshes (`grant_type=refresh_token`, `resource`), the others wait for it (up to 10 s, then the operation fails with a retryable error), and an owner silent for 30 s is taken over. A refresh refused with `invalid_grant` ends the connection (`expired`, journaled `mcp.oauth.reconnect_required`); an unreachable authorization server keeps the tokens for the next try. A rotated refresh token is saved before use. On an upstream `401`, the gateway refreshes once (unless another replica already did) and retries the operation once: a `401` means the upstream did not run it, so even a tool call is safe to replay. A second `401` ends the connection. A `403` with `error="insufficient_scope"` records the challenged scopes, and the member (or an administrator) is asked to reconnect.

**Client credentials**: the token endpoint is discovered as above (or the variant's `tokenEndpoint`), and `grant_type=client_credentials` is sent with `scope` and `resource`, authenticated with the client secret. The token is cached in `mcp_oauth_tokens` for every replica until a minute before it expires, fetched again then, and once more after a `401`. A refusal stores `failed` with the error code. **Connect** on the dashboard fetches a token at once to check the credentials.

**Missing authorization**: a `tools/call` returns a tool error (`isError: true`) saying *This MCP server needs authorization: open `<public URL>/dashboard/mcp/connections` to connect your account, then try again* (for a `SHARED` server: *an administrator must connect it at …*); a `tools/list` returns JSON-RPC error `-32010` with the same message, so the agent's MCP status shows it. `GET /api/v1/mcp/servers` gives `authorization` (`connected`, `needs_authorization`, `expired`, `failed`) and `authorizeUrl`.

## Security choices

- **Redirect URI binding.** One redirect URI, `<TEAMCODE_PUBLIC_URL>/dashboard/mcp/oauth/callback`, registered with the authorization server (in the metadata document, the registration, or by the administrator) and sent in both the authorization and the token request. The specification requires HTTPS redirect URIs ([communication security](https://modelcontextprotocol.io/specification/2026-07-28/basic/authorization/security-considerations#communication-security)), so OAuth needs an HTTPS public URL in production.
- **`state`.** 32 random bytes; only its SHA-256 is stored; created only after the member's CSRF-checked **Connect** (the specification asks to store `state` only after consent, [best practices](https://modelcontextprotocol.io/docs/2026-07-28/tutorials/security/security_best_practices#confused-deputy-problem)); valid ten minutes; deleted at first use; and bound to the browser that started it by a nonce cookie (`HttpOnly`, `Secure` on HTTPS, `SameSite=Lax`, path the callback), because the dashboard session cookie is `SameSite=Strict` and does not come back on the authorization server's redirect. A `state` from another member's browser, a replayed one or an expired one is refused without consuming anything of the victim's.
- **PKCE.** `S256` only, verifier of 32 random bytes encrypted at rest, and no connection to a server whose metadata does not list `S256` ([authorization code protection](https://modelcontextprotocol.io/specification/2026-07-28/basic/authorization/security-considerations#authorization-code-protection)).
- **Mix-up.** The issuer is recorded with the flow and `iss` is validated before the code goes anywhere; the token request goes only to the token endpoint of that recorded issuer.
- **Token audience.** `resource` is sent in every authorization, token and refresh request ([resource parameter](https://modelcontextprotocol.io/specification/2026-07-28/basic/authorization#resource-parameter-implementation)), and a token is only ever sent to the endpoint of the variant it was issued for. TeamCode cannot check the audience of an opaque upstream token; that is the upstream's duty as resource server.
- **No token passthrough.** The gateway never forwards the agent's TeamCode credential upstream, and never accepts an upstream token from an agent: upstream tokens are obtained by TeamCode from the upstream's own authorization server ([access token privilege restriction](https://modelcontextprotocol.io/specification/2026-07-28/basic/authorization/security-considerations#access-token-privilege-restriction)).
- **SSRF.** Every URL learned from a server (`resource_metadata`, `authorization_servers`, every metadata endpoint, the registration, token and revocation endpoints) must be HTTPS, goes through the gateway's public-address check and its pinned DNS resolver (no DNS rebinding), redirects are refused, answers are bounded to 64 KiB and each request to 10 s ([SSRF mitigations](https://modelcontextprotocol.io/docs/2026-07-28/tutorials/security/security_best_practices#server-side-request-forgery-ssrf)). The authorization URL shown to the browser must be `https` too, with its host displayed.
- **Secrets.** Access tokens, refresh tokens, client secrets and verifiers are AES-256-GCM envelopes bound to their row; no API or page returns one; they are not logged; the journal records `mcp.oauth.connected`, `mcp.oauth.disconnected` and `mcp.oauth.reconnect_required` with identifiers only; the gateway scrubs the access token from upstream answers like any credential. An authorization server's `error_description` is never shown (it could echo request content): only its `error` code, when it is a plain token.

## Where the specification and the request differ

- The request asked for dynamic client registration first, then an administrator's client. The 2026-07-28 revision [deprecates dynamic registration](https://modelcontextprotocol.io/specification/2026-07-28/basic/authorization/client-registration#dynamic-client-registration) and sets the order *pre-registered client, client ID metadata document, dynamic registration*. TeamCode follows the specification and serves its own metadata document.
- The request asked for the token URL on a client credentials variant. The extension discovers it through the resource and authorization server metadata; TeamCode does that and keeps `tokenEndpoint` as an optional override for servers that publish no metadata.
- Revocation when an assignment changes is local: the tokens are deleted in the same transaction as the assignment, so they are never used again, but the authorization server is told only on an explicit disconnect (a revocation call cannot run inside that transaction). The access token stays valid at the authorization server until it expires.

## Out of scope

`private_key_jwt` and other JWT client authentication; client secrets that expire (`client_secret_expires_at` is ignored, a rejected registered client is registered again); several authorization servers per resource (the first is used); the experimental and enterprise extensions; a CLI command or companion screen to connect; per-member client credentials; resources, prompts and the 2026-07-28 stateless transport on the upstream side (the gateway's MCP client still speaks 2025-11-25 and earlier).
