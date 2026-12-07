# Protocol 5 contracts

These files describe protocol 5 operations and shared domain examples. The first-release
instance is installed explicitly and serves the `/api/v2` namespace. Validate its public
instance, epoch and first-release capability against the intended replica before registering.
See the [access and upgrade contract](../../docs/API_SECURITY.md).

All identities and catalog hashes here are synthetic. Validate actual image bytes
independently at installation.

- `one-time-transitions.json`: state/intent/result or exact domain error. The
  reducer deliberately does not implement authentication, storage or operation replay.
- `challenge-rounds.json`: D-018 canonical initial identities, exact round/plan
  preconditions, immutable creation records, monotonic one-step delivery and complete
  causal-history recovery. Consumed by `test_challenge_round_contract.py` and physical
  `ChallengeRoundContractTest`. The vectors cover domain rules. The mounted
  rounds routes separately enforce authentication, compare-and-set, replay and storage.
- `icon-pack.json`: valid immutable catalog metadata with both color modes and a dark variant.
- `icon-references.json`: role/pinned references, purpose restrictions and unresolved assets.
- `invalid.json`: a base vector plus a typed path replacement; each must be rejected.
- `theme.json`: complete resolved light/dark palettes, with 36 Material, 12 status
  and 4 chart roles each. Stored colors do not change with generator/library upgrades.
- `config.json`: portable metadata covering goals, all habit modes, one-time items,
  every schedule, metric settings, links, captured icons and optional themes. Package
  identities must be remapped on import; no completion history is included.
- `theme-config-invalid.json`: additional typed mutations rejected on both platforms,
  including primitive coercion, incomplete palettes, graph errors and runtime history.
- `one-time-sync.json`: request/event binding, immutable state-after proofs, monotonic
  projection merge, complete-history recovery and pending causal-chain views. A lost
  reply requires original-ID replay, not an inferred rejection or a rewritten intent.
- `first-release-cross-day-pages.json` contains three complete one-change HTTP responses from an isolated `/api/v2/sync/rounds/changes` run of the shared journey (cursors 3, 5 and 9, limit 1). They exercise the accepted metric definition, its cross-day observation and the deleted goal, including the server's original source fields and round checkpoints.
- `first-release-journey.json` contains the frozen seven sync operations and
  four timer commands used by the container restore rehearsal, plus account, conflict
  and cascade cases for the API matrix. The fixture's
  device ID is bound to its registered installation before its first send;
  every retry preserves the original command, operation and birth context.
- `api.json` retains the retired plain protocol 5 push and bootstrap shapes for offline decoding tests.
  It also covers item policies, appearance, rejection context and asset transfer values. Binding tests
  reject acknowledgements with an incorrect server, device, epoch or content. For live round requests,
  use [challenge examples](challenge-sync.json) or the [first-release journey](first-release-journey.json).
  The [mounted API contract](openapi.json) defines the required request fields.
- `svg.json`: actual UTF-8 XML strings and independent path/structure expectations for
  the bounded static SVG profile. Both `test_svg_inspection.py` and physical-device
  `SvgInspectorTest` validate bytes and complete syntax; neither claims pixel rendering
  or durable installation. Hashes are calculated from these synthetic strings at test time.
- `png.json`: synthetic base64 PNGs with independent RGBA values or rejection categories.
  `test_png_shared.py` and physical-device `PngInspectorTest` use the same bytes, including
  all filters, seven Adam7 passes, 16-bit and transparent images, ICC and malformed inputs.
  These checks perform actual pixel decoding but do not install or transport assets.
- `openapi.json`: first-release protocol 5 operations on mounted routes. Generate with
  `cd backend && uv run --frozen python scripts/export_next_openapi.py`; `--check` is
  included in the backend suite. The full HTTP contract is in [openapi.json](../openapi.json).

Consumed by `backend/tests/test_next_contracts.py`, `test_theme_config_contract.py`
and `backend/tests/test_one_time_sync_contract.py`, `test_next_api_contract.py`; Android instrumentation
`NextContractTest`, `ThemeConfigContractTest`, `OneTimeSyncContractTest`, `NextApiContractTest`.
Do not copy vectors into either module or generate their
expected results from the implementation. New vectors must be consumed by both.

See the [appearance contract](../../docs/APPEARANCE_CONTRACT.md). The [archived protocol 4 examples](../sync-v2/) support offline comparison and retirement tests.
