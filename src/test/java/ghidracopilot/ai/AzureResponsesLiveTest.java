package ghidracopilot.ai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.ai.tool.annotation.Tool;

import ghidracopilot.ai.tools.CopilotToolRegistry;

/**
 * Opt-in end-to-end check of {@link AzureResponsesChatModel} through the real
 * {@link SpringAiChatService} streaming tool loop. Runs only when these are set:
 * AZURE_OPENAI_ENDPOINT, AZURE_OPENAI_API_KEY, AZURE_OPENAI_DEPLOYMENT
 * (optional AZURE_OPENAI_REASONING_EFFORT).
 */
@EnabledIfEnvironmentVariable(named = "AZURE_OPENAI_API_KEY", matches = ".+")
class AzureResponsesLiveTest {

	public static class MathTools {
		final AtomicInteger calls = new AtomicInteger();

		@Tool(description = "Multiply two integers and return the product.")
		public long multiply(long a, long b) {
			calls.incrementAndGet();
			return a * b;
		}
	}

	@AfterEach
	void clearRegistry() throws Exception {
		setRegisteredTools(List.of());
	}

	@Test
	void streamChatRunsToolLoopAgainstAzureResponsesApi() throws Exception {
		MathTools tools = new MathTools();
		setRegisteredTools(List.of(tools));

		AzureResponsesChatModel model = new AzureResponsesChatModel(
			System.getenv("AZURE_OPENAI_ENDPOINT"),
			System.getenv("AZURE_OPENAI_API_KEY"),
			System.getenv("AZURE_OPENAI_DEPLOYMENT"),
			System.getenv("AZURE_OPENAI_REASONING_EFFORT"));
		SpringAiChatService service = new SpringAiChatService(null, model, AiProvider.AZURE_OPENAI, null,
			System.getenv("AZURE_OPENAI_DEPLOYMENT"), null,
			"You are a test assistant. Always use the multiply tool for multiplication.");

		List<ToolCallUpdate> updates = new ArrayList<>();
		StringBuilder deltas = new StringBuilder();
		AtomicReference<String> completed = new AtomicReference<>();
		AtomicReference<String> error = new AtomicReference<>();
		AtomicInteger outputTokens = new AtomicInteger();

		ChatRequest request = new ChatRequest(
			"Use the multiply tool to compute 12345 * 6789, then reply with just the number.",
			null, null, List.of(), updates::add);
		service.streamChat(request, new ChatEventListener() {
			@Override
			public void onDelta(String delta) {
				deltas.append(delta);
			}

			@Override
			public void onToolCallUpdate(ToolCallUpdate update) {
				// tool lifecycle is observed through the request's ToolCallObserver
			}

			@Override
			public void onComplete(String fullContent) {
				completed.set(fullContent);
			}

			@Override
			public void onError(String message) {
				error.set(message);
			}

			@Override
			public void onUsage(int promptTokens, int completionTokens) {
				outputTokens.addAndGet(completionTokens);
			}
		});

		System.out.println("Final answer: " + completed.get());
		System.out.println("Tool updates: " + updates.stream().map(u -> u.toolName() + ":" + u.state()).toList());
		assertEquals(null, error.get());
		assertTrue(tools.calls.get() >= 1, "model should have called the tool");
		assertTrue(completed.get() != null && completed.get().replace(",", "").contains("83810205"),
			"final answer should contain the product, was: " + completed.get());
		assertEquals(completed.get(), deltas.toString(), "streamed deltas should equal the final content");
		assertTrue(outputTokens.get() > 0, "usage should be reported");
	}

	@SuppressWarnings("unchecked")
	private static void setRegisteredTools(List<Object> tools) throws Exception {
		Field field = CopilotToolRegistry.class.getDeclaredField("registeredTools");
		field.setAccessible(true);
		((AtomicReference<List<Object>>) field.get(null)).set(tools);
	}
}
