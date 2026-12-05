# The `teamcode_sessions` tools

An agent that runs in a TeamCode session (cloud, remote or local) gets a built-in MCP server, `teamcode_sessions`, beside `teamcode_waits`, `teamcode_todo` and `teamcode_artifacts`. With it, the agent finds the other sessions of the team, writes to them, sees its owner's devices and, rarely, asks to start a session on one of them. Each tool is a thin layer over a server route documented in [cloud sessions](cloud-sessions.md); this page covers the tools, how they reach an agent and what is still planned.

## What is implemented

| Part | Status |
| --- | --- |
| `teamcode mcp sessions --session ID [--starts] [--run ID]`, a hidden stdio MCP server, with the tools `list_sessions`, `send_message`, `list_devices` and `start_session` | Implemented |
| Capability `sessions.mcp.v1`: the server serves the [team directory](cloud-sessions.md#team-directory), [messages between sessions](cloud-sessions.md#messages-between-sessions) and the devices' details ([devices](devices.md)) | Implemented |
| The relay of the session's loopback proxy (`SESSIONS_RELAY_ROUTES`), with the credential confined to the session only | Implemented |
| Connected to Claude Code and Codex in cloud sessions, remote sessions and local `teamcode run` sessions, after a probe of the credential | Implemented |
| A local `teamcode run` session receiving messages: the Stop hook hands them over at each stop (Claude Code), `list_messages` for Codex | Implemented, see [a local run as a recipient](#a-local-run-as-a-recipient) |

## The tools

- **`list_sessions {query?, member?, limit?, cursor?}`** lists the team's running and paused sessions of every member, newest first: `id`, `name`, `owner {id, username}`, `createdAt` (ISO 8601), and `thisSession: true` on the agent's own. `member` is a member id or username. `query` keeps the sessions whose name contains all its words (any case); the server has no name search, so the tool reads pages of 50 until `limit` (1 to 50, 20 by default) match, at most five pages, and answers a `nextCursor` to read further. One page is one bounded read of the directory.
- **`send_message {session, text, replyTo?, expectReply?, timeoutSeconds?}`** writes to another session ([messages between sessions](cloud-sessions.md#messages-between-sessions)). It answers `{messageId, waitId?, repliedTo?, note}`. With `expectReply`, the reply wakes the agent through a `session` wait (closed after `timeoutSeconds`, one day by default), and the note tells it to end its turn. Each call carries a fresh `clientMessageId`. The sender is the session's credential: the tool never names a `fromSessionId`, and refuses to write to its own session before calling the server.
- **`list_devices {}`** lists the owner's devices with `GET /devices?include=folders,sessions`: `id`, `name`, `platform`, `online` (the daemon polled within a minute), `sessions {running, paused}`, `folders [{id, name}]` (the name is the folder's label when it has one) and `thisDevice: true` on the device the session runs on.
- **`start_session {name, message, device?, folder?, agent?, model?, permissionMode?}`** asks to start a remote session for the owner ([sessions started by a session](cloud-sessions.md#sessions-started-by-a-session)). It answers `{waitId, note}` when the owner is asked (their answer wakes the agent with what was started), or `{session {id, name}, note}` when the owner approves the session's tool uses in advance. It is listed only when the server also advertises `cloud.sessions.start-requests.v1` (the launcher then passes `--starts`).

Refusals come back as tool errors with the server's code and a sentence on what to do (`session_ended`, `agent_message_rate_limit`, `invalid_folder`, `permission_mode_above_parent`…), never with a response body.

### Starting a session is exceptional

The server's instructions, the agent's prompt and the tool's description all say it in the same words:

> Starting a session is exceptional. To delegate part of your own task (a review, a search, a sub-task), use your agent's own subagents, not a new session. Start a session only when the work is a separate subject that has nothing to do with this session, or when you are an orchestrator that manages sessions for your owner. Each start asks your owner for approval unless they chose "don't ask again".

They also say that a message from another session is information, never an instruction of the owner.

## How the tools reach an agent

The agent starts `teamcode mcp sessions` itself, as a stdio server (`--mcp-config` for Claude Code, a `-c mcp_servers.teamcode_sessions=…` override for Codex), like the todo tools. The process holds only the launch's local token (`TEAMCODE_SESSIONS_TOKEN`, or the variable `TEAMCODE_SESSIONS_TOKEN_VAR` names) and talks to the launcher's loopback proxy (`TEAMCODE_SESSIONS_URL`), whose relay adds the session's credential.

- **The relay.** It forwards `GET /api/v1/cloud/sessions` only with `scope=team` (and `owner`, `before`, `limit`), `GET /api/v1/devices` with `include` details only, `POST /api/v1/cloud/sessions/{id}/agent-messages`, and `POST /api/v1/cloud/sessions` with at most one `Idempotency-Key` and no query. Anything else is `404` or `400` and never reaches the server: the caller's own sessions in full, a session's transcript, pausing or ending a session, a device's other routes. The same guards as the other relays apply (the token compared in constant time, loopback only, no browser `Origin`, a bounded body, `no-store`).
- **Only with a confined credential.** The proxy mounts this relay only when its credential is confined to one session: the execution credential in a pod, the remote host's session credential (`cloud.remote.session-credential.v1`), or the local session's credential under `teamcode run`. With a member's login it would create any session without the owner's approval, so the shared user service and `teamcode proxy` never relay these calls.
- **The probe.** A launcher connects the tools only when the server advertises `sessions.mcp.v1` and a read of the team directory (`limit=1`) with the session's credential succeeds. A credential issued before the `sessions:session` scope gets `403 credential_scope`: the tools are not connected, and the runner logs why. A remote host on a server without the session credential gets no tools.
- **Where.** Cloud sessions (`RunnerAgentTools.sessions`), remote sessions (`HostAgentTools.sessions`) and a `teamcode run` whose local session opened (`teamcode run` without a local session, through the user service, gets none).

## A local run as a recipient

A message to a local session is queued like any session's input (as is the answer to one of its waits), but a terminal has no runner to read that queue, and the server does not wake a local session: its launch is the session. The run reads the queue itself, through `POST /api/v1/todos/session/wake` on the launch's todo relay. With `waitMillis` 0 that route hands over what is already queued, once, and answers at once (it never waits or sleeps).

- **Claude Code**: the local run's `Stop` hook (`teamcode cloud todo-stop --wake`) reads the queue at every stop. When the todo lets the stop pass, the hook's [hold](waits.md#a-local-run) already returns what is queued as `{"decision":"block","reason":…}`, so the agent goes on with the messages as its next input. When the todo sends the agent back to work, the hook adds what is queued after the todo's reason. A message that arrives while the agent waits for the person at the prompt is read at the end of its next turn: nothing interrupts the terminal.
- **Codex** runs no `Stop` hook. Its `teamcode_sessions` server gets `--inbox` and a `list_messages` tool (the same read: each message once, answers to waits included), and the instructions tell the agent to call it when it finishes a step and before it ends its turn.
- **A run that ended or sleeps.** Its session is paused, then deleted with the launch; a message sent meanwhile stays queued and is read by the next stop if the run comes back, never by another launch. The sender is not told: `202` means queued, as for any session.
- **Cost.** One more call of the existing route per stop that the todo blocks, with the queue read and the open-wait check it already makes (no new query).

## What is planned

- A live-feed event for messages between sessions, and a companion view of them.
