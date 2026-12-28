(() => {
  // RequestTimeRanges.ts
  var ServiceWorkerRangeNames = new Set([
    "serviceworker" /* SERVICE_WORKER */,
    "serviceworker-preparation" /* SERVICE_WORKER_PREPARATION */,
    "serviceworker-respondwith" /* SERVICE_WORKER_RESPOND_WITH */,
    "serviceworker-routerevaluation" /* SERVICE_WORKER_ROUTER_EVALUATION */,
    "serviceworker-cachelookup" /* SERVICE_WORKER_CACHE_LOOKUP */
  ]);
  var ConnectionSetupRangeNames = new Set([
    "queueing" /* QUEUEING */,
    "blocking" /* BLOCKING */,
    "connecting" /* CONNECTING */,
    "dns" /* DNS */,
    "proxy" /* PROXY */,
    "ssl" /* SSL */
  ]);
  function calculateRequestTimeRanges(request, navigationStart) {
    const result = [];
    function addRange(name, start, end) {
      if (start < Number.MAX_VALUE && start <= end) {
        result.push({ name, start, end });
      }
    }
    function firstPositive(numbers) {
      for (let i = 0;i < numbers.length; ++i) {
        if (numbers[i] > 0) {
          return numbers[i];
        }
      }
      return;
    }
    function addOffsetRange(name, start, end) {
      if (start >= 0 && end >= 0) {
        addRange(name, startTime + start / 1000, startTime + end / 1000);
      }
    }
    function addMaybeNegativeOffsetRange(name, start, end) {
      addRange(name, startTime + start / 1000, startTime + end / 1000);
    }
    const timing = request.timing;
    if (!timing) {
      const start = request.issueTime() !== -1 ? request.issueTime() : request.startTime !== -1 ? request.startTime : 0;
      const hasDifferentIssueAndStartTime = request.issueTime() !== -1 && request.startTime !== -1 && request.issueTime() !== request.startTime;
      const middle = request.responseReceivedTime === -1 ? hasDifferentIssueAndStartTime ? request.startTime : Number.MAX_VALUE : request.responseReceivedTime;
      const end = request.endTime === -1 ? Number.MAX_VALUE : request.endTime;
      addRange("total" /* TOTAL */, start, end);
      addRange("blocking" /* BLOCKING */, start, middle);
      const state = request.responseReceivedTime === -1 ? "connecting" /* CONNECTING */ : "receiving" /* RECEIVING */;
      addRange(state, middle, end);
      return result;
    }
    const issueTime = request.issueTime();
    const startTime = timing.requestTime;
    const endTime = firstPositive([request.endTime, request.responseReceivedTime]) || startTime;
    addRange("total" /* TOTAL */, issueTime < startTime ? issueTime : startTime, endTime);
    if (timing.pushStart) {
      const pushEnd = timing.pushEnd || endTime;
      if (pushEnd > navigationStart) {
        addRange("push" /* PUSH */, Math.max(timing.pushStart, navigationStart), pushEnd);
      }
    }
    if (issueTime < startTime) {
      addRange("queueing" /* QUEUEING */, issueTime, startTime);
    }
    const responseReceived = (request.responseReceivedTime - startTime) * 1000;
    if (request.fetchedViaServiceWorker) {
      addOffsetRange("blocking" /* BLOCKING */, 0, timing.workerStart);
      addOffsetRange("serviceworker-preparation" /* SERVICE_WORKER_PREPARATION */, timing.workerStart, timing.workerReady);
      addOffsetRange("serviceworker-respondwith" /* SERVICE_WORKER_RESPOND_WITH */, timing.workerFetchStart, timing.workerRespondWithSettled);
      addOffsetRange("serviceworker" /* SERVICE_WORKER */, timing.workerReady, timing.sendEnd);
      addOffsetRange("waiting" /* WAITING */, timing.sendEnd, responseReceived);
    } else if (!timing.pushStart) {
      const blockingEnd = firstPositive([timing.dnsStart, timing.connectStart, timing.sendStart, responseReceived]) || 0;
      addOffsetRange("blocking" /* BLOCKING */, 0, blockingEnd);
      addOffsetRange("proxy" /* PROXY */, timing.proxyStart, timing.proxyEnd);
      addOffsetRange("dns" /* DNS */, timing.dnsStart, timing.dnsEnd);
      addOffsetRange("connecting" /* CONNECTING */, timing.connectStart, timing.connectEnd);
      addOffsetRange("ssl" /* SSL */, timing.sslStart, timing.sslEnd);
      addOffsetRange("sending" /* SENDING */, timing.sendStart, timing.sendEnd);
      addOffsetRange("waiting" /* WAITING */, Math.max(timing.sendEnd, timing.connectEnd, timing.dnsEnd, timing.proxyEnd, blockingEnd), responseReceived);
    }
    if (request.endTime !== -1) {
      addRange(timing.pushStart ? "receiving-push" /* RECEIVING_PUSH */ : "receiving" /* RECEIVING */, request.responseReceivedTime, endTime);
    }
    return result;
  }

  // ranges.ts
  window.wedgedRanges = (entry) => {
    const startTime = entry.startTime / 1000;
    return calculateRequestTimeRanges({
      issueTime: () => startTime,
      startTime,
      endTime: entry.responseEnd / 1000,
      responseReceivedTime: entry.responseStart > 0 ? entry.responseStart / 1000 : -1,
      timing: entry.responseStart > 0 ? {
        requestTime: startTime,
        dnsStart: entry.domainLookupStart - entry.startTime,
        dnsEnd: entry.domainLookupEnd - entry.startTime,
        connectStart: entry.connectStart - entry.startTime,
        connectEnd: entry.connectEnd - entry.startTime,
        sslStart: entry.secureConnectionStart > 0 ? entry.secureConnectionStart - entry.startTime : -1,
        sslEnd: entry.connectEnd - entry.startTime,
        sendStart: entry.requestStart - entry.startTime,
        sendEnd: entry.requestStart - entry.startTime,
        proxyEnd: -1
      } : undefined
    }, 0).filter((r) => r.name !== "total" && r.end > r.start && Number.isFinite(r.end * 1000));
  };
})();
