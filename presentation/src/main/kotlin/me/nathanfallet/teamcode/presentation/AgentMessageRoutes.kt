package me.nathanfallet.teamcode.presentation

import io.ktor.http.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import me.nathanfallet.teamcode.api.models.AgentMessageView
import me.nathanfallet.teamcode.api.models.SendAgentMessageRequest
import me.nathanfallet.teamcode.domain.waits.AgentMessageRequest
import me.nathanfallet.teamcode.domain.waits.AgentMessageService

/** A message of at most 16,000 characters with its few fields, encoded. */
private const val AGENT_MESSAGE_BYTES = 96 * 1024

/** A session writes to another session of its team (docs/cloud-sessions.md, "Messages between sessions"); the service decides. */
internal fun Route.agentMessageRoutes(service: AgentMessageService) {
    post("/api/v1/cloud/sessions/{id}/agent-messages") {
        val input = call.jsonBody<SendAgentMessageRequest>(AGENT_MESSAGE_BYTES)
        val sent = service.send(call.principal, call.parameters["id"]!!, AgentMessageRequest(
            input.text, input.fromSessionId, input.replyTo, input.expectReply, input.timeoutSeconds, input.clientMessageId,
        ))
        call.respond(HttpStatusCode.Accepted, AgentMessageView(sent.messageId, sent.targetSessionId, sent.waitId, sent.repliedTo, sent.replyClosed))
    }
}
