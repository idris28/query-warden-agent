package dev.querywarden;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.core.JsonValue;
import com.anthropic.models.beta.messages.BetaCacheControlEphemeral;
import com.anthropic.models.beta.messages.BetaFallbacksParam;
import com.anthropic.models.beta.messages.BetaJsonOutputFormat;
import com.anthropic.models.beta.messages.BetaMessage;
import com.anthropic.models.beta.messages.BetaMessageParam;
import com.anthropic.models.beta.messages.BetaOutputConfig;
import com.anthropic.models.beta.messages.BetaStopReason;
import com.anthropic.models.beta.messages.BetaTextBlockParam;
import com.anthropic.models.beta.messages.MessageCreateParams;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Calls Claude with structured outputs, so every reply is JSON matching {@link #SCHEMA}.
 * The conversation is append-only: the model's full turn is kept (via {@code toParam()}) and
 * error feedback is added as a new user turn.
 */
public final class ClaudeSqlGenerator implements SqlGenerator {

    public static final String MODEL = ModelSettings.DEFAULT_SQL_MODEL;

    private static final Map<String, Object> SCHEMA = Map.of(
            "type", "object",
            "properties", Map.of(
                    "answerable", Map.of("type", "boolean"),
                    "sql", Map.of("type", "string"),
                    "explanation", Map.of("type", "string"),
                    "reason", Map.of("type", "string"),
                    "interpreted_question", Map.of("type", "string"),
                    "clarifying_question", Map.of("type", "string"),
                    "options", Map.of("type", "array", "items", Map.of("type", "string"))),
            "required", List.of("answerable", "sql", "explanation", "reason", "interpreted_question",
                    "clarifying_question", "options"),
            "additionalProperties", false);

    private static final ObjectMapper JSON = new ObjectMapper();

    private final AnthropicClient client;
    private final String model;
    private final BetaOutputConfig.Effort effort;
    private final boolean useFallbacks;

    public ClaudeSqlGenerator(boolean useFallbacks) {
        this(ModelSettings.defaults(), useFallbacks);
    }

    /** The SQL writer for these settings: one model, or simple questions to the small model first. */
    public static SqlGenerator forModels(ModelSettings models, boolean useFallbacks) {
        SqlGenerator big = new ClaudeSqlGenerator(models, useFallbacks);
        if (!models.routing()) return big;
        AnthropicClient client = AnthropicOkHttpClient.fromEnv();
        return new RoutingSqlGenerator(new ClaudeSqlGenerator(client, models.sqlSmallModel(),
                ModelSettings.effortValue(models.sqlSmallEffort()), useFallbacks), big);
    }

    public ClaudeSqlGenerator(ModelSettings models, boolean useFallbacks) {
        this(AnthropicOkHttpClient.fromEnv(), models.sqlModel(), ModelSettings.effortValue(models.sqlEffort()),
                useFallbacks);
    }

    public ClaudeSqlGenerator(AnthropicClient client, String model, BetaOutputConfig.Effort effort, boolean useFallbacks) {
        this.client = client;
        this.model = model;
        this.effort = effort;
        // Only some models support the server-side refusal fallback; never send it to others.
        this.useFallbacks = useFallbacks && ModelSettings.supportsServerFallback(model);
    }

    @Override
    public Conversation open(String systemPrompt) {
        List<BetaMessageParam> history = new ArrayList<>();
        BetaJsonOutputFormat.Schema.Builder schema = BetaJsonOutputFormat.Schema.builder();
        SCHEMA.forEach((k, v) -> schema.putAdditionalProperty(k, JsonValue.from(v)));
        BetaOutputConfig outputConfig = BetaOutputConfig.builder()
                .effort(effort)
                .format(BetaJsonOutputFormat.builder().schema(schema.build()).build())
                .build();
        List<BetaTextBlockParam> system = List.of(BetaTextBlockParam.builder()
                .text(systemPrompt)
                .cacheControl(BetaCacheControlEphemeral.builder().build())
                .build());

        return userText -> {
            history.add(BetaMessageParam.ofUser(userText));
            MessageCreateParams.Builder params = MessageCreateParams.builder()
                    .model(model)
                    .maxTokens(16000L)
                    .systemOfBetaTextBlockParams(system)
                    .outputConfig(outputConfig)
                    .messages(history);
            if (useFallbacks) {
                // On a safety-classifier decline, the API re-runs the request on Anthropic's
                // recommended fallback model inside the same call.
                params.addBeta("server-side-fallback-2026-07-01").fallbacks(BetaFallbacksParam.ofDefault());
            }
            BetaMessage resp;
            try {
                resp = client.beta().messages().create(params.build());
            } catch (RuntimeException e) {
                throw classify(e);
            }
            history.add(resp.toParam());
            Usage usage = Usage.of(resp);

            BetaStopReason stop = resp.stopReason().orElse(null);
            if (BetaStopReason.REFUSAL.equals(stop)) {
                return new Output(false, "", "", "The model declined this request.", usage);
            }
            if (BetaStopReason.MAX_TOKENS.equals(stop)) {
                throw new GeneratorException("The AI's answer was cut off. Try a simpler question.",
                        "max_tokens reached", null);
            }
            String text = resp.content().stream()
                    .flatMap(b -> b.text().stream())
                    .map(t -> t.text())
                    .findFirst()
                    .orElseThrow(() -> new GeneratorException("The AI returned an empty answer. Please try again.",
                            "no text block in response", null));
            try {
                JsonNode n = JSON.readTree(text);
                List<String> options = new java.util.ArrayList<>();
                n.path("options").forEach(o -> {
                    String t = o.asText("").strip();
                    if (!t.isEmpty() && t.length() <= 120 && options.size() < 4 && !options.contains(t)) options.add(t);
                });
                String clarify = n.path("clarifying_question").asText("").strip();
                if (clarify.length() > 300) clarify = clarify.substring(0, 300);
                return new Output(n.path("answerable").asBoolean(false), n.path("sql").asText(""),
                        n.path("explanation").asText(""), n.path("reason").asText(""), usage,
                        n.path("interpreted_question").asText(""), clarify, options);
            } catch (Exception e) {
                throw new GeneratorException("The AI returned an answer that couldn't be read. Please try again.",
                        "invalid JSON from model: " + e.getMessage(), e);
            }
        };
    }

    /** Maps SDK errors to a message that is safe and useful to show, keeping the detail for the log. */
    static GeneratorException classify(RuntimeException e) {
        String detail = e.getClass().getSimpleName() + ": " + e.getMessage();
        String user;
        if (e instanceof com.anthropic.errors.UnauthorizedException
                || e instanceof com.anthropic.errors.NoCredentialsException
                || e instanceof com.anthropic.errors.CredentialResolutionException) {
            user = "The Anthropic API key is missing or was rejected. Check ANTHROPIC_API_KEY.";
        } else if (e instanceof com.anthropic.errors.PermissionDeniedException) {
            user = "The Anthropic API key isn't allowed to use this model.";
        } else if (e instanceof com.anthropic.errors.RateLimitException) {
            user = "The AI service is busy right now (rate limit). Try again in a minute.";
        } else if (e instanceof com.anthropic.errors.AnthropicIoException) {
            user = "Couldn't reach the AI service. Check the internet connection.";
        } else if (e instanceof com.anthropic.errors.InternalServerException) {
            user = "The AI service had a temporary problem. Please try again.";
        } else {
            user = "Something went wrong while asking the AI. Details are in the audit log.";
        }
        return new GeneratorException(user, detail, e);
    }
}
