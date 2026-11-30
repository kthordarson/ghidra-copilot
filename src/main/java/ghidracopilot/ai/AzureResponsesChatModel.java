package ghidracopilot.ai;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import org.springframework.ai.azure.openai.AzureOpenAiChatOptions;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.util.StringUtils;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;
import reactor.core.scheduler.Schedulers;

/**
 * Spring AI {@link ChatModel} backed by the Azure OpenAI <b>Responses API</b>
 * ({@code POST {endpoint}/openai/v1/responses}).
 * <p>
 * Some newer reasoning models (e.g. gpt-6.2-astra) reject function tools on
 * {@code /chat/completions}, so tool calling only works through the Responses API.
 * This model translates Spring AI prompts (system/user/assistant/tool messages and
 * {@link ToolCallback} definitions) into Responses API input items and maps the
 * output back to {@link ChatResponse}s, so {@link SpringAiChatService}'s tool loop
 * works unchanged.
 * <p>
 * Requests are stateless ({@code store=false}). Every output item from a turn
 * (reasoning with encrypted content, messages, function calls) is kept in the
 * returned {@link AssistantMessage}'s metadata and replayed verbatim on the next turn,
 * so the model keeps its reasoning across tool calls.
 */
public class AzureResponsesChatModel implements ChatModel {

	/** Metadata key holding the raw Responses API output items (List of JSON strings). */
	static final String OUTPUT_ITEMS_METADATA_KEY = "azureResponsesOutputItems";

	private static final String RESPONSES_PATH = "/openai/v1/responses";
	private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(30);
	private static final Duration RESPONSE_HEADERS_TIMEOUT = Duration.ofMinutes(5);

	private final ObjectMapper mapper = new ObjectMapper();
	private final HttpClient httpClient;
	private final URI responsesUri;
	private final String apiKey;
	private final String defaultDeployment;
	private final String reasoningEffort;

	public AzureResponsesChatModel(String endpoint, String apiKey, String defaultDeployment,
			String reasoningEffort) {
		this(endpoint, apiKey, defaultDeployment, reasoningEffort,
			HttpClient.newBuilder()
					.connectTimeout(CONNECT_TIMEOUT)
					.proxy(ProxySelector.getDefault())
					// Ghidra's default SSLContext may lack Azure's roots; use JDK + OS trust.
					.sslContext(JdkTrustSslContext.create())
					.build());
	}

	AzureResponsesChatModel(String endpoint, String apiKey, String defaultDeployment,
			String reasoningEffort, HttpClient httpClient) {
		this.responsesUri = URI.create(resolveResponsesUrl(endpoint));
		this.apiKey = Objects.requireNonNull(apiKey, "apiKey");
		this.defaultDeployment = StringUtils.hasText(defaultDeployment) ? defaultDeployment.trim() : null;
		this.reasoningEffort = StringUtils.hasText(reasoningEffort)
				? reasoningEffort.trim().toLowerCase(Locale.ROOT)
				: null;
		this.httpClient = Objects.requireNonNull(httpClient, "httpClient");
	}

	/**
	 * Accepts the resource base URL ({@code https://x.openai.azure.com/}), a {@code .../openai/v1}
	 * base, or a full {@code .../responses} URL, and returns the Responses endpoint.
	 */
	static String resolveResponsesUrl(String endpoint) {
		if (!StringUtils.hasText(endpoint)) {
			throw new IllegalStateException("Azure OpenAI endpoint is required.");
		}
		String url = endpoint.trim();
		int query = url.indexOf('?');
		if (query >= 0) {
			url = url.substring(0, query);
		}
		while (url.endsWith("/")) {
			url = url.substring(0, url.length() - 1);
		}
		if (url.endsWith("/responses")) {
			return url;
		}
		if (url.endsWith("/openai/v1")) {
			return url + "/responses";
		}
		URI uri = URI.create(url);
		if (uri.getScheme() == null || uri.getHost() == null) {
			throw new IllegalStateException("Invalid Azure OpenAI endpoint: " + endpoint);
		}
		String port = uri.getPort() > 0 ? ":" + uri.getPort() : "";
		return uri.getScheme() + "://" + uri.getHost() + port + RESPONSES_PATH;
	}

	URI responsesUri() {
		return responsesUri;
	}

	// ------------------------------------------------------------------ ChatModel

	@Override
	public ChatResponse call(Prompt prompt) {
		ObjectNode body = buildRequestBody(prompt, false);
		HttpResponse<InputStream> response = send(body);
		try (InputStream in = response.body()) {
			JsonNode json = mapper.readTree(in);
			return toChatResponse(json);
		}
		catch (IOException ex) {
			throw new IllegalStateException("Failed to read Azure OpenAI Responses API reply: " + ex.getMessage(), ex);
		}
	}

	@Override
	public Flux<ChatResponse> stream(Prompt prompt) {
		ObjectNode body = buildRequestBody(prompt, true);
		return Flux.<ChatResponse> create(sink -> {
			AtomicReference<InputStream> streamRef = new AtomicReference<>();
			sink.onDispose(() -> closeQuietly(streamRef.get()));
			try {
				HttpResponse<InputStream> response = send(body);
				streamRef.set(response.body());
				StreamAccumulator accumulator = new StreamAccumulator(sink::next);
				try (BufferedReader reader = new BufferedReader(
					new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
					String line;
					while (!sink.isCancelled() && (line = reader.readLine()) != null) {
						accumulator.acceptLine(line);
						if (accumulator.isDone()) {
							break;
						}
					}
				}
				if (sink.isCancelled()) {
					return;
				}
				sink.next(accumulator.finish());
				sink.complete();
			}
			catch (Throwable ex) {
				if (!sink.isCancelled()) {
					sink.error(ex);
				}
			}
		}, FluxSink.OverflowStrategy.BUFFER)
				// Run the blocking HTTP read off the caller's thread so blockLast() stays interruptible;
				// disposing the subscription closes the stream and ends the reader.
				.subscribeOn(Schedulers.boundedElastic());
	}

	@Override
	public ChatOptions getDefaultOptions() {
		return AzureOpenAiChatOptions.builder().deploymentName(defaultDeployment).build();
	}

	// ------------------------------------------------------------------ HTTP

	private HttpResponse<InputStream> send(ObjectNode body) {
		String json;
		try {
			json = mapper.writeValueAsString(body);
		}
		catch (IOException ex) {
			throw new IllegalStateException("Failed to serialise Responses API request", ex);
		}
		HttpRequest request = HttpRequest.newBuilder(responsesUri)
				.timeout(RESPONSE_HEADERS_TIMEOUT)
				.header("api-key", apiKey)
				.header("Content-Type", "application/json")
				.header("Accept", body.path("stream").asBoolean(false) ? "text/event-stream" : "application/json")
				.POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
				.build();
		HttpResponse<InputStream> response;
		try {
			response = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException("Azure OpenAI request interrupted", ex);
		}
		catch (IOException ex) {
			// Message wording keeps SpringAiChatService.isRetryable() working (timeout / connection reset).
			throw new IllegalStateException("Azure OpenAI request failed: " + ex, ex);
		}
		int status = response.statusCode();
		if (status >= 400) {
			String errorBody;
			try (InputStream in = response.body()) {
				errorBody = new String(in.readAllBytes(), StandardCharsets.UTF_8);
			}
			catch (IOException ex) {
				errorBody = "";
			}
			throw new IllegalStateException("Azure OpenAI Responses API error " + status + ": "
					+ extractErrorMessage(errorBody));
		}
		return response;
	}

	private String extractErrorMessage(String body) {
		try {
			JsonNode node = mapper.readTree(body);
			String message = node.path("error").path("message").asText(null);
			if (StringUtils.hasText(message)) {
				return message;
			}
		}
		catch (IOException | RuntimeException ignored) {
			// fall through
		}
		return body.length() > 500 ? body.substring(0, 500) + "..." : body;
	}

	private static void closeQuietly(InputStream in) {
		if (in != null) {
			try {
				in.close();
			}
			catch (IOException ignored) {
				// best effort
			}
		}
	}

	// ------------------------------------------------------------------ request

	ObjectNode buildRequestBody(Prompt prompt, boolean stream) {
		ObjectNode body = mapper.createObjectNode();
		ChatOptions options = prompt.getOptions();

		body.put("model", resolveDeployment(options));
		body.put("stream", stream);
		body.put("store", false);
		body.putArray("include").add("reasoning.encrypted_content");

		List<String> instructions = new ArrayList<>();
		ArrayNode input = body.putArray("input");
		for (Message message : prompt.getInstructions()) {
			appendMessage(message, instructions, input);
		}
		if (!instructions.isEmpty()) {
			body.put("instructions", String.join("\n\n", instructions));
		}

		ArrayNode tools = buildTools(options);
		if (tools != null && !tools.isEmpty()) {
			body.set("tools", tools);
			body.put("tool_choice", "auto");
		}

		if (reasoningEffort != null) {
			body.putObject("reasoning").put("effort", reasoningEffort);
		}
		if (options != null && options.getMaxTokens() != null && options.getMaxTokens() > 0) {
			body.put("max_output_tokens", options.getMaxTokens());
		}
		return body;
	}

	private String resolveDeployment(ChatOptions options) {
		if (options instanceof AzureOpenAiChatOptions azure && StringUtils.hasText(azure.getDeploymentName())) {
			return azure.getDeploymentName().trim();
		}
		if (defaultDeployment != null) {
			return defaultDeployment;
		}
		if (options != null && StringUtils.hasText(options.getModel())) {
			return options.getModel().trim();
		}
		throw new IllegalStateException("Azure OpenAI deployment name is required.");
	}

	private void appendMessage(Message message, List<String> instructions, ArrayNode input) {
		if (message instanceof SystemMessage) {
			if (StringUtils.hasText(message.getText())) {
				instructions.add(message.getText());
			}
		}
		else if (message instanceof UserMessage) {
			input.addObject().put("role", "user").put("content", textOrEmpty(message.getText()));
		}
		else if (message instanceof AssistantMessage assistant) {
			appendAssistant(assistant, input);
		}
		else if (message instanceof ToolResponseMessage toolResponse) {
			for (ToolResponseMessage.ToolResponse response : toolResponse.getResponses()) {
				input.addObject()
						.put("type", "function_call_output")
						.put("call_id", response.id())
						.put("output", textOrEmpty(response.responseData()));
			}
		}
	}

	private void appendAssistant(AssistantMessage assistant, ArrayNode input) {
		// Prefer replaying the exact output items (keeps reasoning + call ids consistent).
		Object raw = assistant.getMetadata() != null ? assistant.getMetadata().get(OUTPUT_ITEMS_METADATA_KEY) : null;
		if (raw instanceof List<?> items && !items.isEmpty()) {
			boolean replayed = true;
			List<JsonNode> parsed = new ArrayList<>();
			for (Object item : items) {
				try {
					parsed.add(mapper.readTree(String.valueOf(item)));
				}
				catch (IOException ex) {
					replayed = false;
					break;
				}
			}
			if (replayed) {
				parsed.forEach(input::add);
				return;
			}
		}

		if (StringUtils.hasText(assistant.getText())) {
			input.addObject().put("role", "assistant").put("content", assistant.getText());
		}
		for (AssistantMessage.ToolCall call : assistant.getToolCalls()) {
			input.addObject()
					.put("type", "function_call")
					.put("call_id", call.id())
					.put("name", call.name())
					.put("arguments", StringUtils.hasText(call.arguments()) ? call.arguments() : "{}");
		}
	}

	private ArrayNode buildTools(ChatOptions options) {
		if (!(options instanceof ToolCallingChatOptions toolOptions)) {
			return null;
		}
		List<ToolCallback> callbacks = toolOptions.getToolCallbacks();
		if (callbacks == null || callbacks.isEmpty()) {
			return null;
		}
		ArrayNode tools = mapper.createArrayNode();
		for (ToolCallback callback : callbacks) {
			ToolDefinition definition = callback.getToolDefinition();
			ObjectNode tool = tools.addObject();
			tool.put("type", "function");
			tool.put("name", definition.name());
			if (StringUtils.hasText(definition.description())) {
				tool.put("description", definition.description());
			}
			tool.set("parameters", parseSchema(definition.inputSchema()));
			// Spring AI schemas don't satisfy strict mode (all-required, no additionalProperties).
			tool.put("strict", false);
		}
		return tools;
	}

	private JsonNode parseSchema(String schema) {
		if (StringUtils.hasText(schema)) {
			try {
				return mapper.readTree(schema);
			}
			catch (IOException ignored) {
				// fall through to an empty object schema
			}
		}
		ObjectNode empty = mapper.createObjectNode();
		empty.put("type", "object");
		empty.putObject("properties");
		return empty;
	}

	private static String textOrEmpty(String text) {
		return text != null ? text : "";
	}

	// ------------------------------------------------------------------ response

	/** Converts a complete Responses API response object into a ChatResponse. */
	ChatResponse toChatResponse(JsonNode response) {
		String status = response.path("status").asText("");
		if ("failed".equals(status)) {
			String message = response.path("error").path("message").asText("unknown error");
			throw new IllegalStateException("Azure OpenAI response failed: " + message);
		}

		StringBuilder text = new StringBuilder();
		List<AssistantMessage.ToolCall> toolCalls = new ArrayList<>();
		List<String> rawItems = new ArrayList<>();
		for (JsonNode item : response.path("output")) {
			rawItems.add(item.toString());
			switch (item.path("type").asText("")) {
				case "message" -> {
					for (JsonNode part : item.path("content")) {
						if ("output_text".equals(part.path("type").asText())) {
							text.append(part.path("text").asText(""));
						}
					}
				}
				case "function_call" -> toolCalls.add(new AssistantMessage.ToolCall(
					item.path("call_id").asText(),
					"function",
					item.path("name").asText(),
					item.path("arguments").asText("{}")));
				default -> {
					// reasoning and other items are only kept for replay
				}
			}
		}
		return buildChatResponse(response, text.toString(), toolCalls, rawItems);
	}

	private ChatResponse buildChatResponse(JsonNode response, String text,
			List<AssistantMessage.ToolCall> toolCalls, List<String> rawItems) {
		Map<String, Object> properties = new LinkedHashMap<>();
		properties.put(OUTPUT_ITEMS_METADATA_KEY, rawItems);
		properties.put("id", response.path("id").asText(""));
		properties.put("status", response.path("status").asText(""));
		AssistantMessage assistant = new AssistantMessage(text, properties, toolCalls);

		ChatResponseMetadata.Builder metadata = new ChatResponseMetadata.Builder()
				.id(response.path("id").asText(""))
				.model(response.path("model").asText(""));
		JsonNode usage = response.path("usage");
		if (usage.isObject()) {
			metadata.usage(new DefaultUsage(
				usage.path("input_tokens").asInt(0),
				usage.path("output_tokens").asInt(0),
				usage.path("total_tokens").asInt(0)));
		}
		return new ChatResponse(List.of(new Generation(assistant)), metadata.build());
	}

	/**
	 * Parses the Responses API server-sent event stream. Text deltas are emitted as they
	 * arrive (as text-only chunks); {@link #finish()} returns the final chunk carrying
	 * no text but all tool calls, replay items and usage, which is what
	 * {@link SpringAiChatService} inspects on the last chunk.
	 */
	final class StreamAccumulator {

		private final Consumer<ChatResponse> deltaSink;
		private final List<JsonNode> doneItems = new ArrayList<>();
		private JsonNode completedResponse;
		private boolean done;
		private boolean streamedText;

		StreamAccumulator(Consumer<ChatResponse> deltaSink) {
			this.deltaSink = deltaSink;
		}

		boolean isDone() {
			return done;
		}

		void acceptLine(String line) throws IOException {
			if (line == null || !line.startsWith("data:")) {
				return; // "event:" lines, comments and blank separators carry nothing we need
			}
			String data = line.substring(5).trim();
			if (data.isEmpty() || "[DONE]".equals(data)) {
				return;
			}
			acceptEvent(mapper.readTree(data));
		}

		void acceptEvent(JsonNode event) {
			String type = event.path("type").asText("");
			switch (type) {
				case "response.output_text.delta" -> {
					String delta = event.path("delta").asText("");
					if (!delta.isEmpty()) {
						streamedText = true;
						deltaSink.accept(new ChatResponse(List.of(new Generation(new AssistantMessage(delta)))));
					}
				}
				case "response.output_item.done" -> {
					JsonNode item = event.path("item");
					if (item.isObject()) {
						doneItems.add(item);
					}
				}
				case "response.completed", "response.incomplete" -> {
					completedResponse = event.path("response");
					done = true;
				}
				case "response.failed" -> {
					String message = event.path("response").path("error").path("message").asText("unknown error");
					throw new IllegalStateException("Azure OpenAI response failed: " + message);
				}
				case "error" -> {
					String message = event.path("message").asText(
						event.path("error").path("message").asText("unknown error"));
					throw new IllegalStateException("Azure OpenAI stream error: " + message);
				}
				default -> {
					// created / in_progress / content_part / reasoning deltas etc. are not needed
				}
			}
		}

		ChatResponse finish() {
			JsonNode response = completedResponse;
			if (response == null || !response.path("output").isArray() || response.path("output").isEmpty()) {
				// Fall back to the items collected from output_item.done events.
				ObjectNode synthetic = mapper.createObjectNode();
				if (response != null && response.isObject()) {
					synthetic.setAll((ObjectNode) response);
				}
				ArrayNode output = synthetic.putArray("output");
				doneItems.forEach(output::add);
				response = synthetic;
			}
			ChatResponse full = toChatResponse(response);
			// Text already streamed as deltas must not be repeated; the final chunk then carries only
			// calls/metadata/usage. If nothing was streamed, deliver the full text here instead.
			AssistantMessage fullMessage = full.getResult().getOutput();
			AssistantMessage finalMessage = new AssistantMessage(streamedText ? "" : fullMessage.getText(),
				fullMessage.getMetadata(), fullMessage.getToolCalls());
			return new ChatResponse(List.of(new Generation(finalMessage)), full.getMetadata());
		}
	}
}
