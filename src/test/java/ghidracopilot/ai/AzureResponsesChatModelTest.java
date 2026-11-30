package ghidracopilot.ai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.ai.azure.openai.AzureOpenAiChatOptions;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

class AzureResponsesChatModelTest {

	private static final ObjectMapper MAPPER = new ObjectMapper();

	private static AzureResponsesChatModel model(String effort) {
		return new AzureResponsesChatModel("https://res.openai.azure.com/", "key", "gpt-6.2-astra", effort);
	}

	@Test
	void resolvesResponsesUrlFromCommonEndpointForms() {
		String expected = "https://res.openai.azure.com/openai/v1/responses";
		assertEquals(expected, AzureResponsesChatModel.resolveResponsesUrl("https://res.openai.azure.com/"));
		assertEquals(expected, AzureResponsesChatModel.resolveResponsesUrl("https://res.openai.azure.com"));
		assertEquals(expected, AzureResponsesChatModel.resolveResponsesUrl("https://res.openai.azure.com/openai/v1/"));
		assertEquals(expected,
			AzureResponsesChatModel.resolveResponsesUrl("https://res.openai.azure.com/openai/v1/responses?x=1"));
		assertEquals("https://res.services.ai.azure.com/api/projects/p/openai/v1/responses",
			AzureResponsesChatModel.resolveResponsesUrl(
				"https://res.services.ai.azure.com/api/projects/p/openai/v1/responses"));
		// A base URL with an unrelated path (e.g. a chat-completions URL) maps to the resource root.
		assertEquals(expected, AzureResponsesChatModel.resolveResponsesUrl(
			"https://res.openai.azure.com/openai/deployments/x/chat/completions"));
		assertThrows(IllegalStateException.class, () -> AzureResponsesChatModel.resolveResponsesUrl(" "));
	}

	@Test
	void buildsRequestWithInstructionsInputToolsAndReasoning() {
		AzureOpenAiChatOptions options = AzureOpenAiChatOptions.builder().deploymentName("dep-1").build();
		options.setToolCallbacks(List.of(tool("decompile", "{\"type\":\"object\",\"properties\":{\"addr\":{\"type\":\"string\"}}}")));

		AssistantMessage priorCall = new AssistantMessage("", Map.of(),
			List.of(new AssistantMessage.ToolCall("call_1", "function", "decompile", "{\"addr\":\"401000\"}")));
		List<Message> messages = List.of(
			new SystemMessage("sys A"),
			new SystemMessage("sys B"),
			new UserMessage("explain"),
			priorCall,
			new ToolResponseMessage(List.of(new ToolResponseMessage.ToolResponse("call_1", "decompile", "int f();"))));

		ObjectNode body = model("high").buildRequestBody(new Prompt(messages, options), true);

		assertEquals("dep-1", body.path("model").asText());
		assertTrue(body.path("stream").asBoolean());
		assertFalse(body.path("store").asBoolean(true));
		assertEquals("reasoning.encrypted_content", body.path("include").get(0).asText());
		assertEquals("sys A\n\nsys B", body.path("instructions").asText());
		assertEquals("high", body.path("reasoning").path("effort").asText());

		JsonNode input = body.path("input");
		assertEquals(3, input.size());
		assertEquals("user", input.get(0).path("role").asText());
		assertEquals("explain", input.get(0).path("content").asText());
		assertEquals("function_call", input.get(1).path("type").asText());
		assertEquals("call_1", input.get(1).path("call_id").asText());
		assertEquals("{\"addr\":\"401000\"}", input.get(1).path("arguments").asText());
		assertEquals("function_call_output", input.get(2).path("type").asText());
		assertEquals("call_1", input.get(2).path("call_id").asText());
		assertEquals("int f();", input.get(2).path("output").asText());

		JsonNode tool = body.path("tools").get(0);
		assertEquals("function", tool.path("type").asText());
		assertEquals("decompile", tool.path("name").asText());
		assertFalse(tool.path("strict").asBoolean(true));
		assertEquals("string", tool.path("parameters").path("properties").path("addr").path("type").asText());
		assertEquals("auto", body.path("tool_choice").asText());
	}

	@Test
	void omitsReasoningAndToolsWhenNotConfigured() {
		ObjectNode body = model(null).buildRequestBody(new Prompt(List.of(new UserMessage("hi"))), false);
		assertEquals("gpt-6.2-astra", body.path("model").asText());
		assertTrue(body.path("reasoning").isMissingNode());
		assertTrue(body.path("tools").isMissingNode());
		assertTrue(body.path("instructions").isMissingNode());
	}

	@Test
	void parsesResponseAndReplaysOutputItemsVerbatim() throws Exception {
		JsonNode response = MAPPER.readTree("""
			{"id":"resp_1","model":"gpt-6.2-astra","status":"completed",
			 "output":[
			   {"type":"reasoning","id":"rs_1","encrypted_content":"ENC","summary":[]},
			   {"type":"message","role":"assistant","content":[{"type":"output_text","text":"Looking."}]},
			   {"type":"function_call","id":"fc_1","call_id":"call_9","name":"decompile","arguments":"{\\"addr\\":\\"1\\"}"}
			 ],
			 "usage":{"input_tokens":11,"output_tokens":7,"total_tokens":18}}
			""");
		AzureResponsesChatModel model = model(null);
		ChatResponse chatResponse = model.toChatResponse(response);

		AssistantMessage out = chatResponse.getResult().getOutput();
		assertEquals("Looking.", out.getText());
		assertTrue(chatResponse.hasToolCalls());
		assertEquals("call_9", out.getToolCalls().get(0).id());
		assertEquals("decompile", out.getToolCalls().get(0).name());
		assertEquals(11, chatResponse.getMetadata().getUsage().getPromptTokens());
		assertEquals(7, chatResponse.getMetadata().getUsage().getCompletionTokens());

		// Next turn: the assistant message must be replayed as the exact output items.
		ObjectNode next = model.buildRequestBody(new Prompt(List.of(new UserMessage("q"), out,
			new ToolResponseMessage(List.of(new ToolResponseMessage.ToolResponse("call_9", "decompile", "ok"))))),
			false);
		JsonNode input = next.path("input");
		assertEquals(5, input.size());
		assertEquals("reasoning", input.get(1).path("type").asText());
		assertEquals("ENC", input.get(1).path("encrypted_content").asText());
		assertEquals("message", input.get(2).path("type").asText());
		assertEquals("function_call", input.get(3).path("type").asText());
		assertEquals("function_call_output", input.get(4).path("type").asText());
	}

	@Test
	void failedResponseThrowsWithMessage() throws Exception {
		JsonNode response = MAPPER.readTree("{\"status\":\"failed\",\"error\":{\"message\":\"boom\"}}");
		IllegalStateException ex = assertThrows(IllegalStateException.class, () -> model(null).toChatResponse(response));
		assertTrue(ex.getMessage().contains("boom"));
	}

	@Test
	void streamEmitsTextDeltasThenFinalChunkWithToolCallsAndUsage() throws Exception {
		List<ChatResponse> deltas = new ArrayList<>();
		AzureResponsesChatModel model = model(null);
		AzureResponsesChatModel.StreamAccumulator acc = model.new StreamAccumulator(deltas::add);
		String[] lines = {
			"event: response.created",
			"data: {\"type\":\"response.created\",\"response\":{\"id\":\"resp_2\"}}",
			"",
			"data: {\"type\":\"response.output_text.delta\",\"delta\":\"Hel\"}",
			"data: {\"type\":\"response.output_text.delta\",\"delta\":\"lo\"}",
			"data: {\"type\":\"response.output_item.done\",\"item\":{\"type\":\"function_call\",\"call_id\":\"c1\",\"name\":\"t\",\"arguments\":\"{}\"}}",
			"data: {\"type\":\"response.completed\",\"response\":{\"id\":\"resp_2\",\"status\":\"completed\",\"output\":["
				+ "{\"type\":\"message\",\"content\":[{\"type\":\"output_text\",\"text\":\"Hello\"}]},"
				+ "{\"type\":\"function_call\",\"call_id\":\"c1\",\"name\":\"t\",\"arguments\":\"{}\"}],"
				+ "\"usage\":{\"input_tokens\":3,\"output_tokens\":4,\"total_tokens\":7}}}",
		};
		for (String line : lines) {
			acc.acceptLine(line);
		}
		assertTrue(acc.isDone());
		assertEquals(2, deltas.size());
		assertEquals("Hel", deltas.get(0).getResult().getOutput().getText());
		assertEquals("lo", deltas.get(1).getResult().getOutput().getText());

		ChatResponse last = acc.finish();
		assertEquals("", last.getResult().getOutput().getText(), "streamed text must not be repeated");
		assertTrue(last.hasToolCalls());
		assertEquals("c1", last.getResult().getOutput().getToolCalls().get(0).id());
		assertEquals(4, last.getMetadata().getUsage().getCompletionTokens());
	}

	@Test
	void streamFallsBackToDoneItemsAndReportsErrors() throws Exception {
		AzureResponsesChatModel model = model(null);
		AzureResponsesChatModel.StreamAccumulator acc = model.new StreamAccumulator(r -> { });
		acc.acceptLine("data: {\"type\":\"response.output_item.done\",\"item\":{\"type\":\"message\",\"content\":[{\"type\":\"output_text\",\"text\":\"Hi\"}]}}");
		acc.acceptLine("data: {\"type\":\"response.completed\",\"response\":{\"id\":\"r\",\"status\":\"completed\"}}");
		assertEquals("Hi", acc.finish().getResult().getOutput().getText(),
			"text never streamed as deltas is delivered in the final chunk");

		AzureResponsesChatModel.StreamAccumulator failing = model.new StreamAccumulator(r -> { });
		IllegalStateException ex = assertThrows(IllegalStateException.class, () -> failing.acceptLine(
			"data: {\"type\":\"response.failed\",\"response\":{\"error\":{\"message\":\"nope\"}}}"));
		assertTrue(ex.getMessage().contains("nope"));
	}

	private static ToolCallback tool(String name, String schema) {
		ToolDefinition definition = ToolDefinition.builder()
				.name(name)
				.description("test tool")
				.inputSchema(schema)
				.build();
		return new ToolCallback() {
			@Override
			public ToolDefinition getToolDefinition() {
				return definition;
			}

			@Override
			public String call(String toolInput) {
				return "{}";
			}
		};
	}
}
