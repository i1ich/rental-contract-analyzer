# Deployment

Status as of T11: all three stacks (`LeaseLensStorageStack`, `LeaseLensApiStack`,
`LeaseLensFrontendStack`) are deployed and live in `sa-east-1`. This doc covers the deploy
recipe end to end.

## Prerequisites

- AWS account + credentials configured (`aws configure` or an SSO profile), same as `photolist-latam`.
- JDK 21 available and used for `java`/Maven — this machine has JDK 8 as the default `java` on
  `PATH` and JDK 21 installed separately (`C:\Users\<you>\.jdks\openjdk-21.0.2` or wherever it
  lives). **Setting `JAVA_HOME` alone is not enough for `cdk`:** `cdk.json`'s app command is
  `java -jar target/leaselens-infrastructure.jar`, which resolves `java` from `PATH` and ignores
  `JAVA_HOME` entirely, so the CDK app still fails to load with `UnsupportedClassVersionError`
  (`class file version 65.0`). Prepend JDK 21's `bin` to `PATH` for the `cdk` commands —
  `$env:PATH = "C:\Users\<you>\.jdks\openjdk-21.0.2\bin;" + $env:PATH` in PowerShell. `JAVA_HOME`
  is still what Maven needs.
- Node.js + `npx` (used to run the AWS CDK CLI: `npx aws-cdk@2.130.0 <command>`, matching the
  `aws-cdk-lib` version pinned in `infrastructure/pom.xml`).

## Build order

The CDK app loads Lambda code from prebuilt shaded jars (`Code.fromAsset(...)`), so Lambda
modules must be packaged *before* `cdk synth`/`cdk deploy`:

```sh
./mvnw -f functions/generate-upload-url/pom.xml package
./mvnw -f functions/extract-text/pom.xml package
./mvnw -f functions/analyze-contract/pom.xml package
./mvnw -f infrastructure/pom.xml package
```

## SSM parameters (create these manually before first deploy — never in CDK/CloudFormation)

| Parameter | Type | Purpose |
|---|---|---|
| `/leaselens/openrouter-api-key` | `SecureString` | OpenRouter API key, read at Lambda cold start (shared by both Lambdas below) |
| `/leaselens/openrouter-model` | `String` | OpenRouter model id for contract analysis (`analyze-contract`) — defaults to `anthropic/claude-sonnet-5` if unset, the only model this project's T12 golden-set gate has actually passed on. Avoid `nvidia/nemotron-3-ultra-550b-a55b:free` here despite being free: it takes ~85s on a real contract, past API Gateway's hard 29s timeout. |
| `/leaselens/openrouter-vision-model` | `String` | OpenRouter model id for scanned-contract OCR transcription (`extract-text`, T6) — defaults to `google/gemini-2.5-flash-lite` if unset. Independent from the analysis model above since transcription and structured-JSON analysis have different cost/quality tradeoffs. |

```sh
aws ssm put-parameter --name /leaselens/openrouter-api-key --type SecureString --value "sk-or-v1-..."
aws ssm put-parameter --name /leaselens/openrouter-model --type String --value "anthropic/claude-sonnet-5"
aws ssm put-parameter --name /leaselens/openrouter-vision-model --type String --value "google/gemini-2.5-flash-lite"
```

LLM calls go through [OpenRouter](https://openrouter.ai) rather than any provider's API directly —
one key, and each step's model is just a config string, swappable via the params above without a
redeploy. This includes T6's OCR fallback: scanned/photographed contracts are transcribed by a
vision-capable model via OpenRouter, **not** AWS Textract — Textract has no regional endpoint in
`sa-east-1`, where this stack lives (confirmed live during the first real deploy: DNS resolution
for `textract.sa-east-1.amazonaws.com` fails outright). Rendering pages locally with PDFBox and
transcribing them via the same OpenRouter integration already used for analysis sidesteps the
region problem entirely instead of requiring a cross-region workaround.

To send either step to a different provider (StepFun), see [LLM_PROVIDERS.md](LLM_PROVIDERS.md).

## Deploy

```sh
cd infrastructure
JAVA_HOME=/path/to/jdk21 npx aws-cdk@2.130.0 deploy LeaseLensStorageStack
JAVA_HOME=/path/to/jdk21 npx aws-cdk@2.130.0 deploy LeaseLensApiStack
JAVA_HOME=/path/to/jdk21 npx aws-cdk@2.130.0 deploy LeaseLensFrontendStack
```

**Deploy the API and the frontend together, API first.** Since `transferConsent` was added
(2026-12-22) the two versions don't mix: the older API rejects the new field as an invalid body, and
the newer API refuses an older page with 400 `TRANSFER_CONSENT_REQUIRED`. Visitors with the old page
cached get that 400 until they reload (see the service worker note under Known issues).

### Frontend (T11): build + sync before/after deploying the stack

`LeaseLensFrontendStack` only creates the S3 bucket + CloudFront distribution — it does **not**
upload the built site. CDK's `BucketDeployment` construct is deliberately not used: on this
project's pinned CDK version (2.130.0), its bundled AWS-CLI Lambda layer fails every time with
`TypeError: unsupported operand type(s) for |: 'type' and 'type'` (a Python 3.9-runtime-vs-newer-
botocore version-skew bug in that old CDK release's shared layer, confirmed live via the custom
resource's CloudWatch logs — not something fixable in our own code short of upgrading CDK).
Sync manually instead, after both `npm run build` and the CDK deploy:

```sh
cd frontend
VITE_API_BASE_URL=https://<api-id>.execute-api.sa-east-1.amazonaws.com/prod npm run build
aws s3 sync dist/ s3://<FrontendBucketName from stack output> --delete
aws cloudfront create-invalidation --distribution-id <FrontendDistributionId from stack output> --paths "/*"
```

The stack outputs `FrontendBucketName`, `FrontendDistributionId`, and `FrontendUrl` — re-run the
sync + invalidation any time the frontend changes; the CDK deploy itself only needs re-running if
the bucket/distribution configuration changes.

## Known issues

- **The service worker serves the previous build after a deploy.** After `aws s3 sync` and a
  *completed* CloudFront invalidation, returning visitors still load the old JS bundle from the
  PWA precache; `registerType: 'autoUpdate'` picks up the new build one reload later. Bypass it
  when verifying a deploy (unregister the service worker and clear caches), and don't treat "the
  live page still looks old" as a failed sync without checking `index.html` at the origin first.
- **`generate-upload-url`'s size check is soft.** It's a client-declared `fileSizeBytes` (see its
  Javadoc) — a presigned PUT can't enforce an upload's actual byte count the way a presigned POST
  policy can. Hard enforcement lives downstream in `ExtractTextHandler.MAX_OBJECT_SIZE_BYTES`,
  which rejects on the object's real `Content-Length` before any parsing or LLM cost (T13).
- **Vision-OCR transcription is not fully deterministic** run-to-run on the same scan. `OcrTextCache`
  keys transcribed text by the S3 object's ETag (48h TTL) so a retry of the same upload reuses its
  transcription and `analyze-contract`'s content-hash cache can hit — confirmed live: 9,101ms on
  the first OCR pass, 112ms on a retry.

## Smoke test (once deployed)

With T4 (`POST /upload-url`) in place, the full flow is upload → analyze, no manual `aws s3 cp`
needed:

```sh
# 1. Get a presigned PUT URL + object key.
curl -X POST https://<api-id>.execute-api.sa-east-1.amazonaws.com/prod/upload-url \
  -H 'Content-Type: application/json' \
  -d '{"fileSizeBytes": 123456, "licenseKey": "<access key>",
       "disclaimerAccepted": true, "disclaimerVersion": "<version in frontend/src/legal/disclaimer.json>",
       "transferConsent": true}'
# => {"uploadUrl": "...", "objectKey": "uploads/<uuid>.pdf", "requiredContentType": "application/pdf", "expiresInSeconds": 900}
#    Gated like step 3: without a valid key, the accepted disclaimer and the consent there is no URL.

# 2. PUT the PDF to that URL — Content-Type MUST match requiredContentType exactly, or S3
#    rejects the signature (403).
curl -X PUT "<uploadUrl from step 1>" \
  -H 'Content-Type: application/pdf' \
  --data-binary @sample-contract.pdf

# 3. Start the analysis. Returns 202 immediately with a job id — it does NOT wait for the result.
curl -X POST https://<api-id>.execute-api.sa-east-1.amazonaws.com/prod/analyze \
  -H 'Content-Type: application/json' \
  -d '{"objectKey": "<objectKey from step 1>", "licenseKey": "<access key>",
       "disclaimerAccepted": true, "disclaimerVersion": "<version in frontend/src/legal/disclaimer.json>",
       "transferConsent": true}'
# => 202 {"jobId": "<uuid>", "status": "pending"}

# 4. Poll until it settles (the frontend polls every 2s).
curl https://<api-id>.execute-api.sa-east-1.amazonaws.com/prod/analyze/<jobId>
# => {"status":"pending"}
#  | {"status":"done","result":{"summary":..., "findings":[...]}}
#  | {"status":"error","errorStatusCode":422,"error":"..."}
```

### Disclaimer gate (smoke-test on every deploy)

`POST /upload-url` and `POST /analyze` both refuse unless the request itself carries `disclaimerAccepted: true` and the
`disclaimerVersion` currently in `frontend/src/legal/disclaimer.json` (enforced by
`DisclaimerGate.CURRENT_VERSION`; per request, always on, checked before the license, any job
record, OCR or LLM spend). A UI-only checkbox would be bypassable, so this is the real gate. After
every backend deploy confirm it still holds — a deploy that breaks it silently re-opens the API:

```sh
# Must be 400 with {"code":"DISCLAIMER_NOT_ACCEPTED","currentVersion":"..."} — no job created.
curl -s -w '
%{http_code}
' -X POST https://<api-id>.execute-api.sa-east-1.amazonaws.com/prod/analyze   -H 'Content-Type: application/json' -d '{"objectKey": "uploads/none.pdf", "licenseKey": "x"}'
# Same with "disclaimerAccepted": false, or a wrong "disclaimerVersion": also 400, same code.
# With the current version but no "transferConsent": 400 TRANSFER_CONSENT_REQUIRED.
# With both and a bad key the license gate answers 403.

# The same three checks against /upload-url — the bypass this endpoint used to have: a bare curl
# must NOT get an "uploadUrl". Order is disclaimer (400) -> consent (400) -> license (401/403) -> S3.
curl -s -w '
%{http_code}
' -X POST https://<api-id>.execute-api.sa-east-1.amazonaws.com/prod/upload-url   -H 'Content-Type: application/json' -d '{}'
# => 400 DISCLAIMER_NOT_ACCEPTED, no "uploadUrl". With the disclaimer fields and the consent
#    but no "licenseKey": 401. With a wrong key: 403. Only all three together return 200.
```

### License keys: monthly expiry and remaining uses

Every key expires at **00:00 UTC on the next 15th after it was created** (created 2026-11-18 →
expires 2026-12-15; created 2026-11-10 → 2026-11-15; created on a 15th → next month's 15th). It is
a plain `expiresAt` attribute on the license record, checked in the same `LicenseStore` read that
runs on every `/upload-url` and `/analyze` call (`LicenseGate`) — no EventBridge, no extra Lambda.
Early revocation is independent of it: set `status` to `revoked` on the record.

- **Renewal is manual.** After the 15th the old key answers 403 with
  `{"code":"LICENSE_EXPIRED"}` (the generic 403 would be less code, but "get a new key" needs a
  different reaction than "try again", and it costs one extra field). There is no auto-renewal and
  no notification: **issue a new `usr1_` key after every 15th**, or the app will answer 403.

  ```powershell
  ./scripts/new-license-key.ps1 -Owner "first user (luna)" -Prefix usr1 -Model "openai/gpt-5.6-luna"
  ```

  Pass the old key's `model` again, if it had one. It is not carried over, and a key without it runs
  on the default model.
- **Keys issued before this feature have no `expiresAt` and never expire.** Backfill an existing
  key once (replace the key; this one is `usr1_…`'s, upper-cased, as stored):

  ```sh
  aws dynamodb update-item --region sa-east-1 --table-name leaselens-analyses     --key '{"contentHash":{"S":"license#<KEY UPPER-CASE>"}}'     --update-expression 'SET expiresAt = :e'     --expression-attribute-values '{":e":{"S":"2026-12-15T00:00:00Z"}}'
  ```
- **Checking a key.** `POST /license-status` with `{"licenseKey": "..."}` returns
  `{"state": "active|exhausted|expired|revoked", "usable": bool, "totalUses", "remainingUses",
  "expiresAt"}` (403 for an unknown key). Read-only, charges nothing, needs no disclaimer, never
  returns the owner label or model. The frontend calls it when a key is pasted and shows "Te
  quedan N de M análisis · vence el 15 de …". Smoke test:
  `curl -X POST .../prod/license-status -H 'Content-Type: application/json' -d '{"licenseKey":"<key>"}'`.
- The 15th is evaluated in UTC (sa-east-1 is UTC-3, so a key stops working at 21:00 local time on
  the 14th).

Changing the text: edit `disclaimer.es.md`, bump `version` and `sha256` in `disclaimer.json` and
`DisclaimerGate.CURRENT_VERSION`, then redeploy backend and frontend together (`DisclaimerGateTest`
fails if any of the three disagree). Clients still on the old version get the 400 until reloaded.
Acceptance is evidenced by the `job_accepted` log line (timestamp, `jobId`, `keyPrefix`,
`disclaimerVersion`); it contains no IP and no contract content. The text is a draft and has not
been reviewed by a lawyer, so the checkbox is a transparency/record measure, not legal protection.

Analysis is asynchronous because it has to be: a real analysis takes ~80-92s on `claude-sonnet-5`
and API Gateway caps a REST integration at a hard, unconfigurable 29s, so the earlier synchronous
version returned 504 on every cache miss. No model is fast enough to fix that — `claude-haiku-4.5`,
the fastest quality-tested candidate, still needed 29.5-38.6s (and failed the T12 gate on quote
fidelity). A failed analysis comes back as HTTP 200 carrying `status: "error"` plus the status code
the synchronous endpoint would have used, so a failed *analysis* stays distinguishable from a
failed *poll*.

Measured live 2026-08-16 after the async switch: `POST /analyze` 202 in **305-378ms**; a cache-miss
text-layer contract settled **done in 81.7s over 37 polls** (14 findings, 14/14 quotes verbatim,
worker Lambda duration 80.0s); cache hits settled in **0.5-2.5s**. Poll requests cost the API
Lambda 5-125ms each.

If the PDF has no native text layer, the worker transparently falls back to vision-model OCR (T6,
via OpenRouter — not AWS Textract, which isn't available in this region) before deciding whether
there's enough usable text. An `errorStatusCode: 422` at that point means OCR itself came up empty
(e.g. a low-quality scan), not simply "scanned PDFs aren't supported". A scanned contract just
takes longer to settle (OCR ~9s on top of the analysis); the 29s cap no longer applies, since
nothing is waiting on the HTTP socket.

The old manual-upload path (`aws s3 cp contract.pdf s3://<bucket>/manual-test/contract.pdf`,
then passing that key straight to `/analyze`) still works too, e.g. for a quick test that skips
presigning.
