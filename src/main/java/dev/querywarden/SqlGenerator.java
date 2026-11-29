package dev.querywarden;

/** Produces SQL for a question. One {@link Conversation} per question so repairs keep context. */
public interface SqlGenerator {

    /** What the model returns for each turn (structured output). */
    /** One model turn. {@code usage} is the tokens and cost of that call ({@link Usage#NONE} if unknown). */
    record Output(boolean answerable, String sql, String explanation, String reason, Usage usage,
                  String interpretedQuestion, String clarifyingQuestion, java.util.List<String> options) {
        public Output {
            if (usage == null) usage = Usage.NONE;
            if (interpretedQuestion == null) interpretedQuestion = "";
            if (clarifyingQuestion == null) clarifyingQuestion = "";
            options = options == null ? java.util.List.of() : java.util.List.copyOf(options);
        }

        public Output(boolean answerable, String sql, String explanation, String reason, Usage usage,
                      String interpretedQuestion) {
            this(answerable, sql, explanation, reason, usage, interpretedQuestion, "", java.util.List.of());
        }

        /** Claude asks the user to choose between readings instead of answering. */
        public static Output clarify(String question, java.util.List<String> options) {
            return new Output(false, "", "", "", Usage.NONE, "", question, options);
        }

        public boolean asksToClarify() {
            return !clarifyingQuestion.isBlank();
        }

        public Output(boolean answerable, String sql, String explanation, String reason) {
            this(answerable, sql, explanation, reason, Usage.NONE, "", "", java.util.List.of());
        }

        public Output(boolean answerable, String sql, String explanation, String reason, Usage usage) {
            this(answerable, sql, explanation, reason, usage, "", "", java.util.List.of());
        }
    }

    /**
     * The SQL writer failed (network, authentication, rate limit, …). {@link #userMessage()} is safe
     * to show to anyone; the full detail is in {@link #getMessage()} and goes only to the audit log.
     */
    final class GeneratorException extends RuntimeException {
        private final String userMessage;

        public GeneratorException(String userMessage, String detail, Throwable cause) {
            super(detail, cause);
            this.userMessage = userMessage;
        }

        public String userMessage() { return userMessage; }
    }

    interface Conversation {
        /** Send the next user turn (the question, or error feedback) and get the model's answer. */
        Output send(String userText);

        /**
         * Hands the question to a stronger model after this one's attempt failed (a rejected or failing
         * query, a refusal or a clarifying question). True if it did: the caller then starts over with
         * the first message. Plain conversations can't, so they return false.
         */
        default boolean escalate() {
            return false;
        }
    }

    Conversation open(String systemPrompt);

    /** Like {@link #open(String)}, knowing the question, so a router can pick the model. */
    default Conversation open(String systemPrompt, String question, boolean followUp) {
        return open(systemPrompt);
    }
}
