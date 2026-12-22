# LeaseLens invariants

**Status: draft, not yet approved by the spec owner (Ilia).**

This file says what the system must do. The code is checked against it, not the other way round.

## Rules for this file

- Each statement has a stable ID. Never reuse an ID.
- A change to a statement needs the owner's approval. Code and tests can change freely.
- Do not weaken a statement to make code or a test pass.
- The status column records what the current code does. `proposed` means the statement is not yet
  documented intent and the owner has to accept or reject it.

Status values: **tested** (an automated test covers it), **by reading** (holds in the code, no
dedicated test), **violated** (see [Known violations](#known-violations)).

## Licenses (LIC)

| ID | Statement | Status |
|---|---|---|
| LIC-1 | `remainingUses` is never below 0. | tested: `LicenseStoreTest` |
| LIC-2 | A use is charged only if the job ends `done` with a result. | tested: `AnalyzeWorkerHandlerTest`; model |
| LIC-3 | One job charges at most one use. | tested: `AnalyzeWorkerHandlerTest`; model |
| LIC-4 | No upload URL is issued and no job is created without a key that is active, unexpired and has uses left. | tested: handler tests |
| LIC-5 | The gate check and the charge use the same definition of "usable". | tested: `SpecVectorsTest`, `LicenseStoreTest` |
| LIC-6 | The number of model analyses started on a key never exceeds its `totalUses`. *(proposed)* | violated |
| LIC-7 | An accepted job completes and is charged even if the key expires while it runs. *(proposed)* | tested: `SpecVectorsTest`; model |
| LIC-8 | A refusal names the real reason: unknown, revoked, expired or exhausted. | tested: `SpecVectorsTest`, `AnalyzeWorkerHandlerTest` |
| LIC-9 | A new key expires at 00:00 UTC on the first 15th strictly after its creation date. | tested in Java and PowerShell against the same vectors |

A result served from the cache is charged like a fresh one.

## Jobs (JOB)

```
(none) --POST /analyze--> PENDING --> DONE
                                  \-> FAILED
```

| ID | Statement | Status |
|---|---|---|
| JOB-1 | The `PENDING` record exists before the worker is started. | by reading |
| JOB-2 | Every accepted job reaches `DONE` or `FAILED`. | tested in part: `AnalyzeContractHandlerTest`; see below |
| JOB-3 | `DONE` and `FAILED` are final. | tested: `AnalyzeWorkerHandlerTest`; model |
| JOB-4 | A failed analysis is reported as HTTP 200 with `status: "error"`. A non-200 answer means the poll failed. | tested: `AnalyzeContractHandlerTest` |
| JOB-5 | No request on the HTTP path waits for a model. | by reading |

## Gates (GATE)

| ID | Statement | Status |
|---|---|---|
| GATE-1 | `/upload-url` and `/analyze` refuse without the current disclaimer version, before any database write or model spend. | tested: `DisclaimerGateTest`, handler tests |
| GATE-2 | No contract leaves the country unless that request carries consent to the transfer. | tested: handler tests |
| GATE-3 | The disclaimer text, its recorded hash and the server's version constant agree. | tested: `DisclaimerGateTest` |

## Analysis output (OUT)

| ID | Statement | Status |
|---|---|---|
| OUT-1 | Every non-empty `clauseQuote` delivered is an exact substring of the text that was analyzed. | tested: `QuoteVerifierTest` |
| OUT-2 | A quote that cannot be traced is removed and the finding has `quoteUnverified: true`. | tested: `QuoteVerifierTest` |
| OUT-3 | A repaired quote has the same numbers (digits or words) and the same negations as the model's quote. | tested in part: `QuoteVerifierTest`; see below |
| OUT-4 | `severity` is one of `red`, `yellow`, `green`. | tested: `AnalyzeWorkerHandlerTest` |
| OUT-5 | If only part of the document was analyzed, the result says so. *(proposed)* | tested: `AnalyzeWorkerHandlerTest` |

## Privacy (PRIV)

| ID | Statement | Status |
|---|---|---|
| PRIV-1 | Contract text never appears in logs or error messages. | tested in part: `LogTest` |
| PRIV-2 | An uploaded file is deleted by the bucket lifecycle after 1 day. | by reading |
| PRIV-3 | The full contract text is stored only for a scanned contract: its transcription is used for 48 hours, then deleted automatically. The disclaimer says so. | tested: `OcrTextCacheTest`; the deletion itself is by reading |
| PRIV-4 | Stored data that quotes a contract has a stated, finite lifetime: results 30 days, jobs 24 hours. *(proposed)* | by reading |

## Outcomes

The closed set of answers. Anything else is a bug.

| Where | Outcome | HTTP | `code` |
|---|---|---|---|
| `/upload-url`, `/analyze` | disclaimer not accepted | 400 | `DISCLAIMER_NOT_ACCEPTED` |
| `/upload-url`, `/analyze` | no consent to the transfer *(new, needs the owner's approval)* | 400 | `TRANSFER_CONSENT_REQUIRED` |
| `/upload-url`, `/analyze` | key missing | 401 | |
| `/upload-url`, `/analyze` | key unknown, revoked, exhausted | 403 | |
| `/upload-url`, `/analyze` | key expired | 403 | `LICENSE_EXPIRED` |
| `/upload-url` | upload URL issued | 200 | |
| `/upload-url` | declared size over 10 MB | 400 | |
| `/analyze` | job accepted | 202 | |
| `/analyze` | bad body or no `objectKey` | 400 | |
| `/analyze` | worker could not be started | 502 | |
| poll | pending, done, error | 200 | |
| poll | job unknown or older than 24 hours | 404 | |
| job error | unusable text | 422 | |
| job error | extraction or model failure | 502 | |
| job error | no use left at charge time | 403 | |
| job error | unexpected failure | 500 | |

## Known violations

One is open. It needs a decision from the owner, not only code.

| ID | How it happens |
|---|---|
| LIC-6 | The gate only reads; the charge comes after the analysis. Parallel requests on a key with one use all reach the model. The key is charged once and the other jobs fail, so the cost is ours, not the user's. The model reproduces it (`spendBounded`). Closing it means reserving a use when the job is accepted and giving it back on failure. |

Two statements hold only in part:

- **JOB-2.** A worker killed by a timeout or lack of memory writes no outcome. The first status poll
  more than 330 seconds after the start records the failure. A job that nobody polls stays
  `PENDING` until its record expires, 24 hours after it was created.
- **OUT-3.** `QuoteVerifier` compares digits and fixed lists of Spanish number words and negations.
  A word missing from the lists can still differ in a repaired quote.

### Statements changed by the owner

- **PRIV-3**, 2026-12-22. It said the full contract text is never stored, while the transcription of
  a scan was kept for 48 hours. The owner kept the cache, changed the statement and had it written
  into the disclaimer (version 2026-12-22.1). DynamoDB deletes expired records in the background,
  usually within a few days, so the disclaimer promises 48 hours of use, not deletion at that hour.

### Fixed

Found by reading the code on 2026-12-17 and fixed on 2026-12-22. None was reproduced against the
deployed system.

| ID | What changed |
|---|---|
| LIC-2, LIC-3 | The result and the charge are written in one transaction, on the condition that the job is still `PENDING`. |
| LIC-3, JOB-3 | A worker claims its job first. A repeated delivery of the same event is ignored. |
| LIC-5, LIC-8 | One definition of a key's state, used by the gate, the charge and the messages. |
| JOB-2 | The status poll fails a job whose worker can no longer be alive. |
| GATE-2 | The API refuses a request without `transferConsent: true`. |
| OUT-3 | Number words and more negations are compared. |
| OUT-4 | An unknown or missing severity becomes `yellow`. |
| OUT-5 | The result carries `truncated: true` and the interface shows a notice. |
