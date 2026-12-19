# /ai [on|off|chat|shell|panel]

The AI assistant answers a question that starts with `?`, for example `? why is /var full`. The question and the answer appear in the **AI panel** to the right of the chat, so the chat keeps only your commands and their output. `/ai` controls the assistant, and so do the two buttons at the bottom of the window.

- `/ai on` and `/ai off` turn the assistant on or off. With `/ai` alone it switches. While it is off, `?` sends nothing. This is the **AI on / AI off** button.
- `/ai chat` and `/ai shell` choose what goes with a question. This is the **Context** button, which shows while AI is on.
- `/ai panel` shows or hides the AI panel (the **×** in its corner closes it too, and the next `?` opens it again). **Clear** in the panel forgets the conversation with the assistant, which also stops earlier questions being sent with the next one. Each conversation has its own.

## Context

| Level | What goes with your question |
| --- | --- |
| **Chat only** | your earlier `?` questions in this conversation and the assistant's replies, so a follow-up such as `? and in /home` makes sense. No shell commands, no output. |
| **Chat + shell** | the same, and also the commands you ran in this conversation and what they printed: the last few, newest first, at most about 8 KB. |

## Questions about Shellogue

When a question is about Shellogue itself, whatever the context level, the assistant is also sent a trimmed copy of Shellogue's own help: a one-line list of the help pages, and the one to three pages that fit the question (at most about 6 KB). That is the same text you read in [`/help`](help:help), so it contains nothing about you or your hosts. A question counts as being about Shellogue when it says *Shellogue*, names one of its commands such as `/pin` or `/visual`, or uses its own words (dashboard, pin icon, live panel, AI context, a keyboard shortcut for a panel). `? why is /var full` is not, and sends nothing extra. The note under each answer lists the help pages that were sent. A question that uses neither its name nor its own words is not recognised, and gets the ordinary answer.

Passwords, keys and tokens are taken out of everything before it leaves, but that only catches the usual shapes. The output of real hosts reaches the provider's servers in **Chat + shell**, so use **Chat only** before you ask about anything you would not paste into a chat. Each answer says what was sent and to which provider. Nothing is sent until you ask.

Whether the assistant is on, and its context level, are kept on the server for your account, so they are the same after a reload, an update, signing in again or using another browser.

## Suggested commands

The assistant only advises. A command it suggests appears with three buttons:

- **Copy** copies it.
- **Paste** puts it in the command box, so you can read and change it and press Enter.
- **Run** runs it on the host the question was asked about, as if you had typed it. A click asks you to confirm first; **Ctrl+click** (Cmd+click on a Mac) runs it without asking. The command appears in the conversation with a small "from AI" tag.

Read a command before you run it: the assistant can be wrong, and what it read could have been written to mislead it.

If the server has no provider key there is no assistant, and `?` and these buttons say so. On a demo account **Chat + shell** is the default, and the assistant is limited to 50 questions. See [what you can type](help:input).
