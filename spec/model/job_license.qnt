// -*- mode: Bluespec; -*-
//
// One license key, several analysis jobs on it: what AnalyzeContractHandler, AnalyzeWorkerHandler,
// AnalysisJobStore and LicenseStore do. Statement IDs refer to ../invariants.md.
//
// Not modeled: OCR, the result cache (every run is assumed to call the model), upload URLs and job
// record expiry. Time is not modeled either: a job can be given up as dead at any moment while it is
// pending, which covers every real deadline, including one that fires while the worker still runs.
//
//   npx @informalsystems/quint@0.35.0 typecheck spec/model/job_license.qnt
//   npx @informalsystems/quint@0.35.0 test --backend=typescript spec/model/job_license.qnt
//   npx @informalsystems/quint@0.35.0 run spec/model/job_license.qnt --backend=typescript \
//     --max-steps=40 --max-samples=5000 --invariant=safe \
//     --witnesses someJobDone keyUsedUp workerOutlivesItsJob duplicateAfterOutcome
//
// `run` samples random traces. It finds counterexamples; it does not prove their absence. The
// witness counts it prints say how much the sample is worth.

module job_license {
  pure val JOBS = Set(1, 2, 3)
  pure val TOTAL_USES = 2

  var remaining: int
  var revoked: bool
  var expired: bool
  // The job record the client polls: "none", "pending", "done", "failed".
  var status: int -> str
  // startedAt is set: some delivery took the job.
  var claimed: int -> bool
  // Deliveries of the asynchronous Lambda event that have not run yet.
  var events: int -> int
  // The delivery that took the job: "idle", "running", "analyzed", "dead".
  var worker: int -> str
  var charges: int -> int
  var modelCalls: int -> int
  // The first outcome ever recorded: "", "done", "failed".
  var firstOutcome: int -> str

  action init = all {
    remaining' = TOTAL_USES,
    revoked' = false,
    expired' = false,
    status' = JOBS.mapBy(_ => "none"),
    claimed' = JOBS.mapBy(_ => false),
    events' = JOBS.mapBy(_ => 0),
    worker' = JOBS.mapBy(_ => "idle"),
    charges' = JOBS.mapBy(_ => 0),
    modelCalls' = JOBS.mapBy(_ => 0),
    firstOutcome' = JOBS.mapBy(_ => ""),
  }

  // LicenseStore.License.isChargeable. Expiry is not part of it (LIC-7).
  def chargeable = remaining > 0 and not(revoked)

  action keyUnchanged = all { revoked' = revoked, expired' = expired }

  action nothingCharged = all { remaining' = remaining, charges' = charges }

  // Every outcome is written on the condition that the record is still PENDING.
  action settle(j: int, outcome: str): bool =
    if (status.get(j) == "pending") all {
      status' = status.set(j, outcome),
      firstOutcome' = firstOutcome.setBy(j, first => if (first == "") outcome else first),
    } else all {
      status' = status,
      firstOutcome' = firstOutcome,
    }

  // ---- POST /analyze: a read-only license check, then PENDING and an async invoke ----
  // Lambda may deliver the event twice.
  action accept(j: int, deliveries: int): bool = all {
    status.get(j) == "none",
    chargeable,
    not(expired),
    status' = status.set(j, "pending"),
    events' = events.set(j, deliveries),
    claimed' = claimed,
    worker' = worker,
    modelCalls' = modelCalls,
    firstOutcome' = firstOutcome,
    nothingCharged,
    keyUnchanged,
  }

  // ---- The worker ----
  // claim(), then the early license check, then the model call.
  action deliver(j: int): bool = all {
    events.get(j) > 0,
    events' = events.setBy(j, n => n - 1),
    if (status.get(j) == "pending" and not(claimed.get(j))) all {
      claimed' = claimed.set(j, true),
      if (chargeable) all {
        worker' = worker.set(j, "running"),
        modelCalls' = modelCalls.setBy(j, n => n + 1),
        status' = status,
        firstOutcome' = firstOutcome,
      } else all {
        worker' = worker,
        modelCalls' = modelCalls,
        settle(j, "failed"),
      },
    } else all {
      claimed' = claimed,
      worker' = worker,
      modelCalls' = modelCalls,
      status' = status,
      firstOutcome' = firstOutcome,
    },
    nothingCharged,
    keyUnchanged,
  }

  action workerMoves(j: int, source: str, target: str): bool = all {
    worker.get(j) == source,
    worker' = worker.set(j, target),
    claimed' = claimed,
    events' = events,
    modelCalls' = modelCalls,
    keyUnchanged,
  }

  action analysisSucceeds(j: int): bool = all {
    workerMoves(j, "running", "analyzed"),
    status' = status,
    firstOutcome' = firstOutcome,
    nothingCharged,
  }

  action analysisFails(j: int): bool = all {
    workerMoves(j, "running", "idle"),
    settle(j, "failed"),
    nothingCharged,
  }

  // markDoneAndCharge: DONE and the charge are one transaction, conditional on PENDING.
  action complete(j: int): bool = all {
    workerMoves(j, "analyzed", "idle"),
    if (status.get(j) == "pending" and chargeable) all {
      remaining' = remaining - 1,
      charges' = charges.setBy(j, n => n + 1),
      settle(j, "done"),
    } else all {
      nothingCharged,
      settle(j, "failed"),
    },
  }

  // The transaction throws; the catch block records a 500.
  action completeThrows(j: int): bool = all {
    workerMoves(j, "analyzed", "idle"),
    settle(j, "failed"),
    nothingCharged,
  }

  // ---- What the platform, the poll and the operator can do ----
  // Timeout or out-of-memory: nothing is written and nothing retries.
  action crash(j: int): bool = all {
    or { worker.get(j) == "running", worker.get(j) == "analyzed" },
    workerMoves(j, worker.get(j), "dead"),
    status' = status,
    firstOutcome' = firstOutcome,
    nothingCharged,
  }

  action workersUnchanged = all {
    claimed' = claimed,
    worker' = worker,
    modelCalls' = modelCalls,
  }

  // The event never reaches a worker.
  action loseEvent(j: int): bool = all {
    events.get(j) > 0,
    events' = events.setBy(j, n => n - 1),
    status' = status,
    firstOutcome' = firstOutcome,
    workersUnchanged,
    nothingCharged,
    keyUnchanged,
  }

  // A status poll finds the job pending past its deadline.
  action giveUp(j: int): bool = all {
    status.get(j) == "pending",
    settle(j, "failed"),
    events' = events,
    workersUnchanged,
    nothingCharged,
    keyUnchanged,
  }

  action jobsUnchanged = all {
    status' = status,
    firstOutcome' = firstOutcome,
    events' = events,
    workersUnchanged,
    nothingCharged,
  }

  action revoke = all { not(revoked), revoked' = true, expired' = expired, jobsUnchanged }

  action expire = all { not(expired), expired' = true, revoked' = revoked, jobsUnchanged }

  // Keeps a trace going when the random choices below pick something that isn't enabled.
  action idle = all { jobsUnchanged, keyUnchanged }

  // Any order of any actions is possible. The weights only make a random trace likely to get
  // somewhere: with every action equally likely, 1 trace in 5000 finished a job.
  action step = {
    nondet j = JOBS.oneOf()
    nondet deliveries = Set(1, 2).oneOf()
    nondet dice = 1.to(12).oneOf()
    if (dice > 1) any {
      accept(j, deliveries),
      deliver(j),
      analysisSucceeds(j),
      complete(j),
      idle,
    } else any {
      analysisFails(j),
      completeThrows(j),
      crash(j),
      loseEvent(j),
      giveUp(j),
      revoke,
      expire,
      idle,
    }
  }

  // ---- Statements that hold ----
  val remainingNotNegative = remaining >= 0                                   // LIC-1
  val usesAreConserved =
    TOTAL_USES - remaining == JOBS.fold(0, (sum, j) => sum + charges.get(j))
  val chargedExactlyWhenDone = JOBS.forall(j =>                               // LIC-2, LIC-3
    charges.get(j) == (if (status.get(j) == "done") 1 else 0))
  val outcomesAreFinal = JOBS.forall(j =>                                     // JOB-3
    firstOutcome.get(j) != "" implies status.get(j) == firstOutcome.get(j))
  val oneModelCallPerJob = JOBS.forall(j => modelCalls.get(j) <= 1)

  val safe = and {
    remainingNotNegative,
    usesAreConserved,
    chargedExactlyWhenDone,
    outcomesAreFinal,
    oneModelCallPerJob,
  }

  // ---- Witnesses: a run that rarely reaches these proves nothing about `safe` ----
  val someJobDone = JOBS.exists(j => status.get(j) == "done")
  val keyUsedUp = remaining == 0
  val workerOutlivesItsJob = JOBS.exists(j =>
    status.get(j) == "failed" and worker.get(j) == "analyzed")
  val duplicateAfterOutcome = JOBS.exists(j =>
    firstOutcome.get(j) != "" and events.get(j) > 0)

  // ---- Broken by the current code ----
  val spendBounded =                                                          // LIC-6
    JOBS.fold(0, (sum, j) => sum + modelCalls.get(j)) <= TOTAL_USES

  // Three jobs pass the read-only gate on a key with two uses, and all three call the model.
  run overspendTest =
    init
      .then(accept(1, 1))
      .then(accept(2, 1))
      .then(accept(3, 1))
      .then(deliver(1))
      .then(deliver(2))
      .then(deliver(3))
      .expect(not(spendBounded))

  // ---- Scenarios: the model can reach what it should, and handles what used to break ----
  run normalFlowTest =
    init
      .then(accept(1, 1))
      .then(deliver(1))
      .then(analysisSucceeds(1))
      .then(complete(1))
      .expect(and { status.get(1) == "done", remaining == TOTAL_USES - 1, safe })

  run secondDeliveryIsIgnoredTest =
    init
      .then(accept(1, 2))
      .then(deliver(1))
      .then(analysisSucceeds(1))
      .then(complete(1))
      .then(deliver(1))
      .expect(and { status.get(1) == "done", modelCalls.get(1) == 1, charges.get(1) == 1 })

  run failedWriteKeepsTheUseTest =
    init
      .then(accept(1, 1))
      .then(deliver(1))
      .then(analysisSucceeds(1))
      .then(completeThrows(1))
      .expect(and { status.get(1) == "failed", remaining == TOTAL_USES })

  // JOB-2: a crash leaves the job pending until a poll gives it up.
  run crashedJobSettlesTest =
    init
      .then(accept(1, 1))
      .then(deliver(1))
      .then(crash(1))
      .expect(status.get(1) == "pending")
      .then(giveUp(1))
      .expect(and { status.get(1) == "failed", remaining == TOTAL_USES })

  run lateWorkerChargesNothingTest =
    init
      .then(accept(1, 1))
      .then(deliver(1))
      .then(analysisSucceeds(1))
      .then(giveUp(1))
      .then(complete(1))
      .expect(and { status.get(1) == "failed", remaining == TOTAL_USES })

  // LIC-7.
  run expiryDoesNotStopAnAcceptedJobTest =
    init
      .then(accept(1, 1))
      .then(expire)
      .then(deliver(1))
      .then(analysisSucceeds(1))
      .then(complete(1))
      .expect(and { status.get(1) == "done", charges.get(1) == 1 })
}
