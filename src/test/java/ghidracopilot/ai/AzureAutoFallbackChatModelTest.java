package ghidracopilot.ai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;

import reactor.core.publisher.Flux;

class AzureAutoFallbackChatModelTest {

	private static final String AZURE_ERROR = "Status code 400, \"{\"error\": {\"message\": "
		+ "\"Function tools with reasoning_effort are not supported for gpt-6.2-astra in /v1/chat/completions. "
		+ "To use function tools, use /v1/responses or set reasoning_effort to 'none'.\"}}\"";

	private static ChatResponse reply(String text) {
		return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
	}

	private static ChatModel failing(RuntimeException ex, AtomicInteger calls) {
		return new ChatModel() {
			@Override
			public ChatResponse call(Prompt prompt) {
				calls.incrementAndGet();
				throw ex;
			}

			@Override
			public Flux<ChatResponse> stream(Prompt prompt) {
				calls.incrementAndGet();
				return Flux.error(ex);
			}
		};
	}

	private static ChatModel answering(String text) {
		return new ChatModel() {
			@Override
			public ChatResponse call(Prompt prompt) {
				return reply(text);
			}

			@Override
			public Flux<ChatResponse> stream(Prompt prompt) {
				return Flux.just(reply(text));
			}
		};
	}

	@Test
	void detectsResponsesApiErrorInCauseChain() {
		assertTrue(AzureAutoFallbackChatModel.requiresResponsesApi(
			new IllegalStateException("wrapper", new RuntimeException(AZURE_ERROR))));
		assertFalse(AzureAutoFallbackChatModel.requiresResponsesApi(new RuntimeException("Status code 401")));
	}

	@Test
	void streamFallsBackAndStaysOnResponses() {
		AtomicInteger primaryCalls = new AtomicInteger();
		ChatModel model = new AzureAutoFallbackChatModel(
			failing(new RuntimeException(AZURE_ERROR), primaryCalls), () -> answering("ok"));

		Prompt prompt = new Prompt("hi");
		assertEquals("ok", model.stream(prompt).blockLast().getResult().getOutput().getText());
		assertEquals("ok", model.call(prompt).getResult().getOutput().getText());
		assertEquals(1, primaryCalls.get());
	}

	@Test
	void unrelatedErrorsPropagate() {
		ChatModel model = new AzureAutoFallbackChatModel(
			failing(new RuntimeException("Status code 401"), new AtomicInteger()), () -> answering("ok"));
		assertThrows(RuntimeException.class, () -> model.call(new Prompt("hi")));
	}
}
