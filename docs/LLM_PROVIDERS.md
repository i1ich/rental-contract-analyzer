# LLM providers

Both model calls (contract analysis and vision OCR) go to a configurable provider. The public API
and the frontend are the same whichever is active. Code: `functions/shared/.../llm/LlmProvider.java`.

| | `openrouter` (default) | `stepfun` |
|---|---|---|
| Base URL | `https://openrouter.ai/api/v1` | `https://api.stepfun.ai/v1` (pay-as-you-go) or `https://api.stepfun.ai/step_plan/v1` (Step Plan) |
| Analysis model | `anthropic/claude-sonnet-5` | `step-5` |
| OCR model | `google/gemini-2.5-flash-lite` | `step-3.7-flash` |
| Analysis `max_tokens` / timeout | 12000 / 60s | 32000 / 200s |
| Extra request fields | none | `response_format: json_object`, `reasoning_effort`, image `detail: high` |

## SSM parameters (`sa-east-1`, all optional)

| Parameter | Effect |
|---|---|
| `/leaselens/llm-provider` | `openrouter` or `stepfun` for analysis. Missing: `openrouter`. A typo fails the analysis rather than falling back. |
| `/leaselens/llm-vision-provider` | Same, for OCR of scans. Set independently. |
| `/leaselens/stepfun-api-key` | `SecureString`. Holds the StepFun key named `aws_key_rca1`. |
| `/leaselens/stepfun-base-url` | Set only for Step Plan. |
| `/leaselens/stepfun-model`, `/leaselens/stepfun-vision-model` | Model override. |
| `/leaselens/stepfun-reasoning-effort` | `low`, `medium` (default), `high`, ... |

The `openrouter-*` parameters are unchanged (see [DEPLOYMENT.md](DEPLOYMENT.md)).

## Set up StepFun

```powershell
./scripts/set-stepfun-key.ps1
```

```powershell
./scripts/check-stepfun.ps1
```

The first stores the key with hidden input. The second shows which endpoint accepts it. If only
`step_plan` answers:

```powershell
aws ssm put-parameter --region sa-east-1 --name /leaselens/stepfun-base-url --type String --overwrite --value "https://api.stepfun.ai/step_plan/v1"
```

## Try it on one key first

A license key can pin its own provider and model, without touching anyone else:

```powershell
./scripts/new-license-key.ps1 -Owner "test stepfun" -Prefix stp -Uses 5 -Model stepfun:step-5
```

Override forms: `stepfun:<model>`, `openrouter:<model>`, a bare id containing `/` (OpenRouter, as
on keys issued earlier), any other bare id (the default provider). The override covers analysis
only; OCR follows `llm-vision-provider`.

## Switch the default

```powershell
aws ssm put-parameter --region sa-east-1 --name /leaselens/llm-provider --type String --overwrite --value stepfun
```

```powershell
aws ssm put-parameter --region sa-east-1 --name /leaselens/llm-vision-provider --type String --overwrite --value stepfun
```

Settings are cached per Lambda execution environment, so a change (including a rotated key) applies
on the next cold start. Redeploying the API stack, or editing a function's configuration, forces
one. Rollback is the same commands with `openrouter`.

Results are cached by contract text **and** provider/model, so switching never serves the other
model's cached analysis.

## Before switching the default

- **Quality gate.** `step-5` passes gate v2 (below); `step-3.7-flash` was only run on v1 and failed.
- **Data use.** StepFun's [Terms of Service](https://platform.stepfun.ai/docs/en/agreement/userservice.md)
  §4.1(ii) grant it a license to use prompts and outputs "for any purpose"; training is spelled out
  for its Startup / early-access programs. The [privacy policy](https://platform.stepfun.ai/docs/en/agreement/userprivacy.md)
  says servers are in the US and names StepFun Technology (HK) Limited. Contracts contain personal
  data of both parties, and this has not been part of the pending legal review.
- **Step Plan scope.** Its docs describe it as a subscription for coding tools and agent
  platforms. Use from a web app backend is neither allowed nor forbidden in what was read.

Terms and docs read 2026-12-17.

## Verified on prod, 2026-12-17

The stored key is a **Step Plan** key: `/v1` answers `quota_exceeded`, `/step_plan/v1` works, so
`/leaselens/stepfun-base-url` is set to the latter. Synthetic one-page contract, no personal data:

| Run | Models | Whole job | Model call | Verbatim quotes |
|---|---|---|---|---|
| OpenRouter, text PDF | `claude-sonnet-5` | 52.4s | | 6 / 6 |
| OpenRouter, scan | `gemini-2.5-flash-lite` + `claude-sonnet-5` | 48.8s | | 7 / 7 |
| StepFun analysis, text PDF | `step-5` | 29.3s | 11.4s | 5 / 5 |
| StepFun OCR and analysis, scan | `step-3.7-flash` + `step-5` | 22.7s | OCR 7.9s | 5 / 5 |

This shows the plumbing works. It says nothing about recall on real contracts (next section). After the test `llm-vision-provider` was set back to `openrouter`; `llm-provider` was
never set, so **production defaults are still OpenRouter**. The temporary test keys were revoked.

## Golden-set gate on StepFun, 2026-12-17

### Method v1 (raw model quotes), superseded

Gate: recall >= 80% and no quote that isn't verbatim. 3 contracts, 20 annotated findings, 3 runs per
model, Step Plan endpoint, `reasoning_effort: medium`, called directly (not through the Lambdas).

| Model | Recall, runs 1/2/3 | Non-verbatim quotes | Seconds per contract (mean, worst) | Gate |
|---|---|---|---|---|
| `step-5` | 20, 19, 19 of 20 | 1, 2, 2 | 16-17, 23 | fail |
| `step-3.7-flash` | 19, 17, 19 of 20 | 2, 3, 3 | 72-85, 121 | fail |

No flagged quote was invented: each is an altered copy of real contract text (one letter or word
changed, a colon added after a section heading, two passages joined with "..."). Every response was
valid JSON and finished normally. For comparison, `claude-sonnet-5` passed with 20/20
([model_benchmark.md](model_benchmark.md)).

### Method v2 (quotes verified by code), current

**New metrics: don't compare them with v1 numbers.** The order of checking changed: the model's
output first goes through `QuoteVerifier` (as in production), then the gate scores what a user
would see. A near-copy is replaced by the contract's own passage; a quote that can't be traced is
removed and the finding flagged.

Admission: recall >= 80%, **0 removed quotes** (the model quoted something that isn't there) and 0
non-verbatim quotes delivered. Repaired quotes are reported, not failed.

| Model | Run | Recall | Exact | Repaired | Removed | Seconds per contract (mean, worst) | Gate |
|---|---|---|---|---|---|---|---|
| `step-5` | 1 | 20/20 | 37 | 2 | 0 | 16.5, 17.9 | pass |
| `step-5` | 2 | 19/20 | 36 | 2 | 0 | 17.4, 19.4 | pass |
| `step-5` | 3 | 20/20 | 44 | 2 | 0 | 19.9, 26.1 | pass |

`claude-sonnet-5` was not rerun. Its v1 pass had no non-verbatim quotes, so the verifier would not
have changed them.
