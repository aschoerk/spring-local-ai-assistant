# Proposal: model-scoped and host-scoped settings

Status: draft, nothing implemented.

## 1. What is wrong today

Every editable value has exactly one value for the whole installation, and the two axes
that would make a difference are mixed in the same files.

**The model axis.** `temperature` is stored once, at the top level of
`ai-settings.json` (`LlmSettingsService.persist`), and handed to the request builder
through `AiSettings.temperature()`, which `ResponsesStreamClient.post` writes into the
request body unconditionally. The connection form is where the user types it, but
`LlmSettingsService.merge` and `updateConnection` fold it back into the single global
value (`temperatureOf(request)` then `withTemperature(...)`). Consequences:

- Editing the temperature of connection B changes connection A as well.
- Adding a connection with a temperature overwrites the active connection's temperature
  (`addConnection` passes `temperatureOf(request)` as the new global value).
- Switching models in the chat page's selector keeps the temperature of the model that
  was active before. Reasoning models that reject or ignore `temperature`, and local
  `llama-server` models that want 0.6 while the hosted model wants 0.7, cannot be served
  from one value.
- `maxToolRounds` (`ToolSettingsService`, `AppProperties.getMaxToolRounds`) is read once
  per answer in `ChatService` and applies to every model. A small local model that gives
  up after three tool rounds and a large model that needs twenty get the same budget.

**The host axis.** `tool-settings.json` holds values that describe the machine the server
runs on next to values that describe behaviour:

- `allowedBasePath` — `/home/llmuser/shared` on the development machine,
  `/data/shared` in `docker-compose.yml` (`ALLOWED_BASE_PATH`).
- `searchBaseUrl` — `http://localhost:8888` against `http://searxng:8080`.
- `shellEnabled`, `shellAllowlist` — the compose file runs with `SHELL_ENABLED=false`,
  the dev machine has `mvn`, `bwrap`, `node` installed.
- `activeConnection` / `model` — a `llama-server` at `localhost:11434` is reachable from
  one machine only, yet selecting it changes the active model for every installation
  that shares the file.

`ToolSettingsService.mergePersisted` lets the persisted file win over the environment
defaults, so a `tool-settings.json` copied or synced between hosts carries the other
host's paths and wins there.

Values that only exist as environment variables today are purely machine properties and
cannot be edited at all: `mavenTimeoutSeconds`, `playwrightTimeoutSeconds`,
`angularTimeoutSeconds`.

**Capabilities.** `ModelCapabilityService` derives image input and image output from the
provider's `/models` list. Providers that publish nothing, or publish it wrongly, leave
no way to say "this model does accept images".

## 2. Two axes, three classes

A setting gets exactly one class. The class decides which scope may override it. The
machine axis and the model axis do not multiply into a per-host-per-model matrix.

| Class    | Overridden by                                                        |
|----------|----------------------------------------------------------------------|
| `global` | nothing (today's behaviour)                                          |
| `model`  | the connection, and within it the model id                            |
| `machine`| the host the server runs on                                          |

Resolution for a `model`-class setting, per request:

```
value for (connection id, model id)  ->  connection default  ->  global default  ->  env default
```

Resolution for a `machine`-class setting:

```
value in this host's file  ->  shared value  ->  env default
```

`host` here means the machine running the server. The other reading — the provider host —
is the existing `LlmConnection` scope, and section 4 extends it with the model level.

## 3. Which setting belongs where

| Setting | Class | Reason |
|---|---|---|
| `temperature` | model | reasoning models reject it, local models want other values |
| `sendTemperature` (new) | model | some models must not receive the parameter at all |
| `maxToolRounds` | model | tool-calling strength differs per model |
| `imageInput` (new, `auto\|yes\|no`) | model | overrides the probed capability |
| `imageOutput` (new, `auto\|yes\|no`) | model | same, for image generation |
| `maxOutputTokens` (candidate) | model | per-model limit |
| `allowedBasePath` | machine | absolute path, exists on one machine only |
| `searchBaseUrl` | machine | SearXNG sits at a different address per host |
| `shellEnabled` | machine | compose runs with it off |
| `shellTimeoutSeconds` | machine | speed of the machine |
| `mavenTimeoutSeconds`, `playwrightTimeoutSeconds`, `angularTimeoutSeconds` | machine | speed of the machine, currently env only |
| `shellAllowlist` | machine | installed binaries differ |
| `activeConnection`, `model` | machine | a local endpoint is reachable from one host only |
| `shellAlwaysAsk` | global | policy; must not be weakened by a copied file |
| `fetchAllowlist`, `fetchDenylist` | global | policy, same argument |
| `fetchEnabled`, fetch timeouts and limits | global | no per-machine difference |
| `searchMaxResults`, `searchLanguage`, `searchCategories`, `searchTimeoutSeconds`, `searchMaxOutputChars` | global | user preference, not machine property |
| `shellMaxOutputChars`, `shellApprovalTimeoutSeconds`, `roundLimitExtraRounds`, `roundLimitTimeoutSeconds` | global | behaviour, not machine property |
| `configDir`, `shellSandbox`, `apiToken`, `apiTokenFile` | startup only | security boundary; a per-host file that can switch it off is a hole |
| API keys | nowhere | browser `localStorage` per connection, never written |

## 4. Storage

Two files stay shared and portable, one file is per machine.

**`ai-settings.json` (shared).** `temperature` stays as the global default. Each entry in
`connections` gains two optional objects:

```json
{
  "temperature": 0.7,
  "activeConnection": "openrouter",
  "connections": [
    {
      "id": "openrouter",
      "label": "OpenRouter",
      "provider": "openrouter",
      "baseUrl": "https://openrouter.ai/api/v1",
      "model": "google/gemini-2.5-flash",
      "models": ["google/gemini-2.5-flash", "openai/gpt-5"],
      "defaults": { "temperature": 0.7, "maxToolRounds": 12 },
      "modelSettings": {
        "openai/gpt-5": { "temperature": null, "sendTemperature": false },
        "google/gemini-2.5-flash": { "temperature": 0.4, "maxToolRounds": 20, "imageOutput": "yes" }
      }
    }
  ]
}
```

`models` stays a list of strings, so the picker and older readers are unaffected. Absent
keys mean "inherit"; `temperature: null` together with `sendTemperature: false` means the
parameter is left out of the request body. Unknown keys are ignored on read, because
`LlmSettingsService.loadPersisted` walks the tree with `JsonNode` lookups and never binds
it strictly.

**`tool-settings.json` (shared).** Unchanged shape. It keeps holding every value and acts
as the fallback for machines without their own file.

**`host-settings.<hostId>.json` (per machine).** Only the `machine`-class keys:

```json
{
  "allowedBasePath": "/home/llmuser/shared",
  "searchBaseUrl": "http://localhost:8888",
  "shellEnabled": true,
  "shellTimeoutSeconds": 60,
  "mavenTimeoutSeconds": 900,
  "shellAllowlist": ["mvn", "git status"],
  "activeConnection": "llama-local",
  "model": "qwen3-coder"
}
```

The host id comes from `app.host-id` / `HOST_ID`, defaulting to
`InetAddress.getLocalHost().getHostName()`. Inside a container the hostname is the random
container id, so `docker-compose.yml` has to set `HOST_ID: docker`. Without a resolvable
id nothing is written and the server behaves exactly as today. A machine file is created
on the first save of a machine-class value from the settings page.

No migration is needed: `tool-settings.json` remains the fallback layer, so an existing
installation keeps its values and the host file starts out empty.

## 5. Code

- `ModelSettings` (new record, all fields nullable): `Double temperature`, `Boolean
  sendTemperature`, `Integer maxToolRounds`, `String imageInput`, `String imageOutput`,
  `Integer maxOutputTokens`, plus `ModelSettings merge(ModelSettings moreSpecific)`.
- `LlmConnection`: two new components, `ModelSettings defaults` and
  `Map<String, ModelSettings> modelSettings`; `ModelSettings forModel(String model)`
  returns `defaults.merge(modelSettings.get(model))`. `toView()` emits both.
- `AiSettings`: `effectiveTemperature()` = `active().forModel(model()).temperature()`,
  falling back to the stored global `temperature()`. `temperature()` stays for the global
  default. `withModelSettings(connectionId, model, settings)` for the write path.
- `ResponsesStreamClient.post`: use `active.effectiveTemperature()` and omit the
  `temperature` key when `sendTemperature` is false.
- `ChatService` (the `props.getMaxToolRounds()` read at the top of the answer loop) and
  `RoundLimitService`: resolve rounds from the request's effective `AiSettings` instead of
  the global `AppProperties`, because `ChatRequest` may override connection and model per
  message.
- `ModelCapabilityService.supportsImages` / `producesImages`: consult the explicit
  `imageInput` / `imageOutput` override before probing, `auto` keeps the current
  behaviour.
- `LlmSettingsService`: `readConnection` and `persist` handle `defaults` and
  `modelSettings`; `mergeConnection`, `buildConnection` and `merge` carry them through;
  `validateConnection` gains the range checks that do not exist today (temperature 0..2,
  rounds 1..100).
- New `HostSettingsService` (or a second concern inside `ToolSettingsService`): resolves
  the host id, reads and writes `host-settings.<id>.json`, overlays the machine-class keys
  on the shared `ToolSettings`, and reports which keys are overridden for this host.
- `AppProperties`: `hostId`, `hostSettingsFile` (pattern with the id), and the three
  machine timeouts (`maven`, `playwright`, `angular`) added to the machine class so the
  settings page can edit them.
- `ToolSettings`: machine-class keys marked in `toView()`; add `hostId`, `hostFile`,
  `overriddenKeys` to `ToolSettingsService.currentView()`.

## 6. API and UI

No new endpoint for the model level: `PUT /api/settings/connections/{id}` gains `defaults`
and `modelSettings` in `ConnectionRequest`, so one save writes the whole connection.

`PUT /api/settings/tools` keeps its single body; the service decides per key whether it
goes into the shared file or into this host's file. `DELETE /api/settings/host` drops this
machine's overrides. `GET /api/settings/tools` gains
`host: { id, source, file, overriddenKeys }`.

Settings page:

- LLM connections card: each model row in the picker gets an expander with
  temperature (inherit / override / do not send), max tool rounds, image input and image
  output (`auto` / `yes` / `no`). The connection-level defaults sit under the model list.
- Shell and file tools, web search: a "this machine only" marker on the machine-class
  fields, the host id next to it, and a *Reset to shared* button.
- The chat page needs no change; the effective temperature is visible in the request log
  the browser already shows.

## 7. Tests

- `LlmSettingsServiceTest`: per-model override resolves before the connection default
  before the global value; `sendTemperature: false` round-trips through the file.
- `LlmSettingsServiceWireMockTest`: with an override for the active model, the posted
  body carries the overridden temperature; with `sendTemperature: false` the key is absent.
- `ToolSettingsServiceTest`: machine file wins over shared values; global-class keys stay
  in the shared file; no host id means today's behaviour.
- `ModelCapabilityServiceTest`: `yes`/`no` overrides the probe, `auto` falls through.
- `SettingsControllerMockMvcTest`: new view fields, connection PUT with `modelSettings`,
  `DELETE /api/settings/host`.
- e2e: settings spec sets a temperature for one model and checks it survives a reload and
  does not change the other model.

## 8. Not in scope

API keys, the config directory and its protection, the API token and the shell sandbox
stay startup configuration. A file the tools and the LLM can influence should not be able
to move the base path or switch off the protection per machine or per model. Per-user
profiles, per-conversation settings and a cross product of host and model are out of
scope.

## 9. Open questions

1. Should `shellAlwaysAsk` and the fetch deny list become machine-class after all? The
   proposal keeps them global so a synced file cannot weaken them; the cost is that a
   stricter list on one machine has to be typed twice.
2. Should the active connection really be per machine? The proposal says yes, because a
   `localhost` endpoint exists on one host only. It means the two hosts can disagree about
   where new messages go.
3. Is a global-defaults editor needed, or are the environment defaults enough as the
   bottom of the chain?
4. Stages: (a) model-scoped temperature and capability overrides, (b) `maxToolRounds` per
   model, (c) host file with the machine-class keys and the host id, (d) UI. (a) and (c)
   are independent and each is worth shipping on its own.
