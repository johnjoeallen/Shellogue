package io.shellogue.ai;

import java.util.List;
import java.util.function.Consumer;

/** What the assistant needs from a model: a conversation in, text out as it is written. One implementation exists; a second is one class. */
interface AiProvider {

    record Message(String role, String content) { }

    /** Where requests go, for telling the person (a host name, never a key). */
    String endpoint();

    String model();

    /**
     * Sends the conversation and hands each piece of the answer to {@code onText} as it arrives. Returns the whole answer.
     *
     * @throws AiFailure when the service cannot answer; the message is safe to show
     */
    String stream(List<Message> messages, Consumer<String> onText) throws AiFailure;

    /** The whole answer at once. */
    default String complete(List<Message> messages) throws AiFailure { return stream(messages, text -> { }); }
}
