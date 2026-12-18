# /ai

`/ai` decides what a `?` question carries with it. It does the same as the **AI on** and **AI off** button at the bottom of the window.

- **AI on:** a question that starts with `?` is sent with your last few commands from this conversation and what they printed. At most about 8 KB goes, the newest first, with passwords, keys and tokens taken out before it leaves. The assistant can then answer about what you were just doing.
- **AI off:** only the question is sent, with no commands or output.

Either way nothing is sent until you ask, and every answer says what was sent and to which provider. The output of real hosts reaches the provider's servers when context is on, so turn it off before you ask about anything you would not paste into a chat.

The assistant only advises. It cannot run anything. Commands it suggests appear as buttons that put the command in the command box, and you press Enter if you want it. Its answers can be wrong, so read a command before you run it. See [what you can type](help:input).

If the server has no provider key there is no assistant, and `?` and this button say so. On a demo account the assistant is on, with context, and limited to 50 questions.
