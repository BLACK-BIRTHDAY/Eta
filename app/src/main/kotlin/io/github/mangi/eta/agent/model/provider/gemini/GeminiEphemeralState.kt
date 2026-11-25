package io.github.mangi.eta.agent.model.provider.gemini

import org.json.JSONArray
import org.json.JSONObject

/** 签名与搜索步骤只属于当前 run；稳定会话 codec 不读取这些字段。 */
internal object GeminiEphemeralState {
    private const val STEPS = "_eta_gemini_steps"
    private const val CONTENT_PARTS = "_eta_gemini_content_parts"
    private const val VERTEX_PARTS = "_eta_vertex_parts"
    private const val RUN_START = "_eta_gemini_run_start"
    private const val PENDING_SUGGESTIONS = "_eta_gemini_pending_suggestions"

    fun steps(message: JSONObject): JSONArray? = message.optJSONArray(STEPS)

    fun attachSteps(message: JSONObject, steps: JSONArray) {
        message.put(STEPS, JSONArray(steps.toString()))
    }

    fun contentParts(message: JSONObject): JSONArray? = message.optJSONArray(CONTENT_PARTS)

    fun attachContentParts(message: JSONObject, parts: JSONArray) {
        if (parts.length() > 0) {
            message.put(CONTENT_PARTS, JSONArray(parts.toString()))
        }
    }

    fun vertexParts(message: JSONObject): JSONArray? = message.optJSONArray(VERTEX_PARTS)

    fun attachVertexParts(message: JSONObject, parts: JSONArray) {
        message.put(VERTEX_PARTS, JSONArray(parts.toString()))
    }

    fun copyAssistantState(source: JSONObject, target: JSONObject) {
        steps(source)?.let { attachSteps(target, it) }
        contentParts(source)?.let { attachContentParts(target, it) }
        vertexParts(source)?.let { attachVertexParts(target, it) }
        attachPendingSuggestions(target, pendingSuggestions(source))
    }

    fun pendingSuggestions(message: JSONObject): JSONArray =
        message.optJSONArray(PENDING_SUGGESTIONS) ?: JSONArray()

    fun attachPendingSuggestions(message: JSONObject, suggestions: JSONArray) {
        if (suggestions.length() > 0) message.put(PENDING_SUGGESTIONS, JSONArray(suggestions.toString()))
    }

    fun markRunStart(message: JSONObject) {
        message.put(RUN_START, true)
    }

    fun isRunStart(message: JSONObject): Boolean = message.optBoolean(RUN_START)

    fun hasPendingToolResponse(messages: JSONArray): Boolean {
        for (index in messages.length() - 1 downTo 0) {
            val message = messages.optJSONObject(index) ?: continue
            if (message.optString("role") == "assistant") {
                val steps = steps(message)
                if (steps != null) {
                    return (0 until steps.length()).any {
                        steps.optJSONObject(it)?.optString("type") == "function_call"
                    }
                }
                val vParts = vertexParts(message)
                if (vParts != null) {
                    return (0 until vParts.length()).any {
                        vParts.optJSONObject(it)?.optJSONObject("functionCall") != null
                    }
                }
                val cParts = contentParts(message)
                if (cParts != null) {
                    return (0 until cParts.length()).any {
                        cParts.optJSONObject(it)?.optJSONObject("functionCall")?.optString("name")?.isNotBlank() == true
                    }
                }
                val toolCalls = message.optJSONArray("tool_calls")
                if (toolCalls != null && toolCalls.length() > 0) {
                    return message.optString("thoughtSignature").isNotBlank() ||
                        message.optString("thought_signature").isNotBlank() ||
                        toolCalls.optJSONObject(0)?.let {
                            it.optString("thoughtSignature").isNotBlank() || it.optString("thought_signature").isNotBlank()
                        } == true
                }
                return false
            }
        }
        return false
    }

    fun withoutState(message: JSONObject): JSONObject =
        if (!message.has(STEPS) &&
            !message.has(CONTENT_PARTS) &&
            !message.has(VERTEX_PARTS) &&
            !message.has(RUN_START) &&
            !message.has(PENDING_SUGGESTIONS)
        ) {
            message
        } else {
            JSONObject(message.toString()).apply {
                remove(STEPS)
                remove(CONTENT_PARTS)
                remove(VERTEX_PARTS)
                remove(RUN_START)
                remove(PENDING_SUGGESTIONS)
            }
        }
}
