package ghidracopilot.ai;

import java.util.Locale;
import java.util.function.Supplier;

import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;

import ghidra.util.Msg;
import reactor.core.publisher.Flux;

/**
 * Azure OpenAI chat model that starts on {@code /chat/completions} and permanently switches
 * to the Responses API the first time Azure rejects a request with
 * "Function tools with reasoning_effort are not supported ... use /v1/responses"
 * (e.g. gpt-6.2-astra). This avoids requiring the user to set the "Azure OpenAI API" option
 * per deployment.
 */
public class AzureAutoFallbackChatModel implements ChatModel {

	private final ChatModel chatCompletionsModel;
	private final Supplier<ChatModel> responsesModelFactory;
	private volatile ChatModel responsesModel;

	public AzureAutoFallbackChatModel(ChatModel chatCompletionsModel, Supplier<ChatModel> responsesModelFactory) {
		this.chatCompletionsModel = chatCompletionsModel;
		this.responsesModelFactory = responsesModelFactory;
	}

	@Override
	public ChatResponse call(Prompt prompt) {
		ChatModel active = responsesModel;
		if (active != null) {
			return active.call(prompt);
		}
		try {
			return chatCompletionsModel.call(prompt);
		}
		catch (RuntimeException ex) {
			if (!requiresResponsesApi(ex)) {
				throw ex;
			}
			return switchToResponses().call(prompt);
		}
	}

	@Override
	public Flux<ChatResponse> stream(Prompt prompt) {
		ChatModel active = responsesModel;
		if (active != null) {
			return active.stream(prompt);
		}
		return chatCompletionsModel.stream(prompt)
				.onErrorResume(AzureAutoFallbackChatModel::requiresResponsesApi,
					ex -> switchToResponses().stream(prompt));
	}

	@Override
	public ChatOptions getDefaultOptions() {
		return chatCompletionsModel.getDefaultOptions();
	}

	private synchronized ChatModel switchToResponses() {
		if (responsesModel == null) {
			Msg.info(this, "Azure deployment rejected function tools on /chat/completions; "
				+ "switching to the Responses API. Set 'Azure OpenAI API' to 'responses' to skip this probe.");
			responsesModel = responsesModelFactory.get();
		}
		return responsesModel;
	}

	/** True if the error (or any cause) is Azure telling us to use /v1/responses for tools. */
	static boolean requiresResponsesApi(Throwable ex) {
		for (Throwable cursor = ex; cursor != null; cursor = cursor.getCause()) {
			String message = cursor.getMessage();
			if (message != null) {
				String lower = message.toLowerCase(Locale.ROOT);
				if (lower.contains("/v1/responses") && lower.contains("function tools")) {
					return true;
				}
			}
			if (cursor.getCause() == cursor) {
				break;
			}
		}
		return false;
	}
}
