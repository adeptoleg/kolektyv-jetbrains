# collective-phpstorm

PhpStorm / IntelliJ plugin «Kolektyv» (id `dev.kolektyv.ide`): the room of the Collective multi-agent system (Laravel app on
`http://127.0.0.1:18200`) inside the IDE.

## Build and test

- `sh scripts/verify.sh` — offline build (`buildPlugin`) + unit tests. It runs in a sandbox with **no network**:
  only dependencies already in the Gradle cache resolve. **Do not add new dependencies** (they cannot be downloaded).
  Available: the IntelliJ Platform of the local PhpStorm 2026.3 (build 263, Kotlin 2.4 stdlib, Gson
  `com.google.gson`, Swing / JB UI), JUnit 4.13.2 for tests.
- Kotlin, JVM 21. Package `dev.kolektyv.phpstorm` (kept; the plugin id is `dev.kolektyv.ide`). Plugin descriptor `src/main/resources/META-INF/plugin.xml`.
- Unit tests (`src/test/kotlin`) cover pure logic only (JSON parsing, mapping, formatting) — no IDE test framework.
- Room page script: behaviour tests in `src/test/js/room.test.js` (Node, minimal DOM, no packages); `RoomScriptTest` runs
  them when `node` is on the PATH and is skipped otherwise.

## Collective HTTP API

- OpenAPI: `docs/collective-api.json` (server prefix `/api`, so paths are `/api/v1/...`).
- Real responses: `docs/samples/` (`task.json` — task card with nodes and questions, `events.json` — feed page with
  `cursor.last_id` / `has_more`, `status.json`).
- Auth: `Authorization: Bearer <token>` (Sanctum; issued by `php artisan collective:token <email>`), `Accept: application/json`.
- Errors: JSON `{error, message}` with HTTP 4xx — show `message` to the user.

## Rules

- Marketplace texts are in `plugin.xml`, in English. A change that the user can see adds a line on top of `<change-notes>` in
  the same pull request; a new capability also updates `<description>`. The release publishes both as they are in `main`.
- User-facing text — only through `I18n.message(key)` with keys in `src/main/resources/messages/KolektyvBundle*.properties` (English base + 31 languages, same keys and placeholders — `I18nTest`); Ukrainian is the source of meaning. Code, identifiers, comments — English.
- The token is a secret: store it in `PasswordSafe`, never in settings XML, logs or notifications.
- Network calls never on the EDT: background thread / coroutine, UI updates via `invokeLater`.
- Task tab page (`src/main/resources/kolektyv/room.*`, JCEF): server text only through `textContent` / text nodes —
  never `innerHTML` or similar, no network, no new script sources (CSP: nonce only); a new page request is a new case
  in `RoomRequests` with its field checks. JCEF classes only in `TaskRoomEditor.kt` (loaded through the optional
  `kolektyv-jcef.xml`).
