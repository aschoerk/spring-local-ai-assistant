# Chat use cases (sequence diagrams)

One PlantUML file per use case of sending a user message in lsai. Each file
renders on its own and marks what it adds on top of the case it is built from.

| File | Use case | Base | What it adds |
|---|---|---|---|
| `01-simple-message.puml` | thinking and answer, no tool | – | reference case |
| `02-one-tool.puml` | the model asks for one tool, then answers | 1 | `tools[]` in the request, `function_call` items, SSE `tool-call` / `tool-result`, `input[]` growth, a second round, `toolCalls` in `done` |
| `03-tool-with-approval.puml` | the shell tool asks before it may run without the timeout | 2 | the blocking tool call, SSE `shell-approval`, `POST /api/shell/approvals/{id}`, the `interactive()` gate, allowlists, `DENY` / `TIMEOUT` |
| `04-tool-with-steer.puml` | the user steers a running answer | 2 | `POST /api/steer/{conversationId}` beside the open stream, three `drain()` points, skipped call outputs, SSE `steer`, one more round |
| `05-tool-with-stop.puml` | the user stops a running answer | 2 | `SseStream.closed`, no interrupt of the model thread, approvals fall back to the normal timeout, the answer is stored anyway |
| `06-image-generation.puml` | image generation | 1 | `imageGeneration` flag, no function tools, the hosted `image_generation` tool, media from `output_item.done`, attachments |

Conventions in the files:

- orange participant box – does not occur in the base case
- red solid arrow (`-[#C62828]>`) – step the base case does not have
- `== DIFF n: … ==` – divider where the delta starts, `n` matches the legend

## Rendering

Checked against the local PlantUML server (`PlantUML PicoWebServer 1.2026.8`,
`localhost:9999`), hex-encoded GET, no `x-plantuml-diagram-error` on any file:

| File | Diagram size | Participants |
|---|---|---|
| `01-simple-message.puml` | 2335 × 1246 | 7 |
| `02-one-tool.puml` | 2325 × 2197 | 8 |
| `03-tool-with-approval.puml` | 2545 × 2128 | 9 |
| `04-tool-with-steer.puml` | 1833 × 1661 | 7 |
| `05-tool-with-stop.puml` | 2062 × 1551 | 8 |
| `06-image-generation.puml` | 2284 × 1836 | 8 |

PicoWebServer answers a POST with a PNG whatever the path says, so use the
encoded GET form:

```bash
curl -s "http://localhost:9999/svg/~h$(xxd -p -c 999999 slai/docs/usecases/02-one-tool.puml)" -o 02.svg
```

With a jar instead: `java -jar plantuml.jar -tsvg slai/docs/usecases/*.puml`.

## Code anchors

- `ChatController.chatStream(...)`, inner `SseStream` (`interactive()` is `!closed`)
- `ChatService.streamChat(...)`, `ChatService.runRound(...)`
- `ResponsesStreamClient.post(...)`, `StreamEventParser.consume(...)`, `MediaItems.fromOutputItem(...)`
- `ToolCallExecutor.execute(...)`, `ToolRegistry.execute(...)`
- `ShellTools.runShellCommand(...)`, `ShellApprovalService.decide/ask/answer`, `ShellApprovalController.answer`
- `SteerController.steer(...)`, `SteerService.steer/waiting/drain`
- `ChatController.storeGeneratedMedia(...)`, `AttachmentService.storeGenerated(...)`
