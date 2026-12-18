package io.shellogue.ai;

/** The assistant could not answer. The message is written for the person using it and never carries a key or a provider's raw reply. */
class AiFailure extends Exception {
    enum Kind { NOT_CONFIGURED, BUSY, LIMIT, PROVIDER, TIMEOUT, BAD_REQUEST }

    final Kind kind;

    AiFailure(Kind kind, String message) { super(message); this.kind = kind; }
}
