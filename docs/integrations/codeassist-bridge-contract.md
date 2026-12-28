# CodeAssist IPC Bridge Contract

Status: implementation is present in the CodeAssist bridge PRs. Release signing compatibility, full CI, and real-device acceptance are still required before either PR is merged or an APK is called production-ready.

## Android component

- Package: `com.yugahashimoto.andcode`
- Service: `com.yugahashimoto.andcode.runtime.bridge.CodeAssistBridgeService`
- Bind action: `com.yugahashimoto.andcode.action.BIND_CODEASSIST_BRIDGE`
- Protocol: Android `Messenger`; request=1, response=2, event=3.
- Bundle keys: `request_id`, `operation`, `payload`, `ok`, `error`.
- Binding must be restricted to the CodeAssist package/signing identity. No unauthenticated exported command endpoint.

## Existing client operations

| Operation | Request payload | Response |
|---|---|---|
| health | empty | `{ "healthy": boolean }` |
| models | empty | provider catalog |
| create_session | `{ "directory": string, "title"?: string }` | `{ "id": string }` |
| abort | `{ "sessionId": string }` | acknowledgement |
| prompt | `{ "sessionId": string, "directory": string, "text": string, "providerId"?: string, "modelId"?: string, "agent"?: string }` | message parts |

All responses/events preserve request IDs, bound payload sizes and timeouts, and clean up callbacks after cancellation or disconnect. Workspace sync is bounded to 20,000 files / 512 MiB and uses SHA-256 optimistic concurrency: a file changed in CodeAssist while AndiCode is working is never overwritten; the chat receives a sync warning instead.

## Required operations before integration is complete

- Permission decisions: session ID, permission ID, `once|always|reject`, remember flag. Delegate to `RuntimeTarget.respondToPermission`; never auto-approve.
- Question answer/reject: request ID and answer matrix. Delegate to `answerQuestion` / `rejectQuestion`.
- Workspace list/read/write/delete against the exact project root. Writes must use expected-content checks to reject stale overwrites.
- Correlated event forwarding for session/tool/permission/question/error events using the actual event schema.

## Runtime architecture

Use `AndCodeApplication.runtimeRegistry` and the existing OpenCode `RuntimeTarget`. The local target already wraps `LocalOpenCodeBackend`, `LocalOpenCodeAcpRuntime`, and `ClaudeWorkspaceFiles`. Do not instantiate a second agent runtime. CodeAssist project paths live in another app's external-files sandbox, so the bridge must not pass those paths directly to the AndiCode runtime. Instead, `CodeAssistWorkspaceMirror` copies the project through the authenticated CodeAssist ContentProvider into a deterministic AndiCode-owned `/workspace/.andcode/bridge/<id>` directory before each prompt, then copies agent changes back after the turn.

## Acceptance tests

1. CodeAssist binds and reads health plus provider/model catalog.
2. Create a session in an actual CodeAssist project.
3. Prompt returns correlated progress events and final assistant text.
4. A tool permission blocks execution until explicit allow/deny.
5. A user question pauses execution and resumes only after an answer.
6. Agent file creation/edit is readable from CodeAssist.
7. Stale writes are rejected after a concurrent editor modification.
8. Abort cancels the active turn and releases resources.
9. An unrelated application cannot bind and invoke privileged operations.

Do not mark ready or merge until Android service tests and cross-app acceptance tests pass. The current unit tests cover deterministic mirror mapping and pinned CodeAssist caller identity; they do not replace the real-device acceptance checks above.


AndiCode's reproducible debug build uses the non-production signing certificate SHA-256 `9ba20961f9d9e14cc3bdf1f75ff14aecdb3ba83fbca506cfc279997ce5a6a8a9`. The AndiCode release signing secrets are not configured in this repository, so the PR can produce a stable debug APK but cannot produce a release-signed APK.
