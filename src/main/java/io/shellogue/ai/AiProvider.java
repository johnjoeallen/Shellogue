package io.shellogue.ai;

import java.util.List;

/** What the assistant needs from a model: a conversation in, text out. One implementation exists; a second is one class. */
interface AiProvider {

    record Message(String role, String content) { }

    /** Where requests go, for telling the person (a host name, never a key). */
    String endpoint();

    String model();

    /** @throws AiFailure when the provider cannot answer; the message is safe to show. */
    String complete(List<Message> messages) throws AiFailure;
}
