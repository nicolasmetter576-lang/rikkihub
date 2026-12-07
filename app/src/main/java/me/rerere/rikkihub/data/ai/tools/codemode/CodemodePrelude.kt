package me.rerere.rikkihub.data.ai.tools.codemode

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal object CodemodePrelude {
    fun buildBootstrapScript(
        tools: List<CodemodeToolDescriptor>,
    ): String {
        val toolEntriesJson = buildJsonArray {
            for (t in tools.sortedWith(compareBy({ it.namespace }, { it.jsIdentifier }, { it.stableId }))) {
                add(
                    buildJsonObject {
                        put("name", t.jsIdentifier)
                        put("originalName", t.originalName)
                        put("stableId", t.stableId)
                        put("namespace", t.namespace)
                        put("description", t.description.take(240))
                    }
                )
            }
        }.toString()

        val reservedJson = buildJsonArray {
            for (r in CodemodeIdentifier.RESERVED_TOOL_NAMES.sorted()) {
                add(JsonPrimitive(r))
            }
        }.toString()

        return """
"use strict";
(() => {
  const _reserve = globalThis.__cmReserve;
  const _invoke = globalThis.__cmInvoke;
  const _discover = globalThis.__cmDiscover;
  const _output = globalThis.__cmOutput;
  const _console = globalThis.__cmConsole;
  const _store = globalThis.__cmStore;
  const _load = globalThis.__cmLoad;
  const _exit = globalThis.__cmExit;
  const _done = globalThis.__cmDone;
  const _heartbeat = globalThis.__cmMarkProgress;

  delete globalThis.__cmReserve;
  delete globalThis.__cmInvoke;
  delete globalThis.__cmDiscover;
  delete globalThis.__cmOutput;
  delete globalThis.__cmConsole;
  delete globalThis.__cmStore;
  delete globalThis.__cmLoad;
  delete globalThis.__cmExit;
  delete globalThis.__cmDone;
  delete globalThis.__cmMarkProgress;

  const _stringify = JSON.stringify;
  const _parse = JSON.parse;
  const _defineProperty = Object.defineProperty;
  const _getOwnPropertyNames = Object.getOwnPropertyNames;
  const _getOwnPropertySymbols = Object.getOwnPropertySymbols;
  const _getOwnPropertyDescriptor = Object.getOwnPropertyDescriptor;
  const _freeze = Object.freeze;
  const _create = Object.create;
  const _keys = Object.keys;
  const _isArray = Array.isArray;
  const _Promise = Promise;
  const _Error = Error;
  const _String = String;
  const _hasOwn = Object.prototype.hasOwnProperty;

  // Allow subclass/object property assignment on frozen built-in prototypes ("override mistake" fix).
  function enableOverride(obj) {
    if (!obj || (typeof obj !== "object" && typeof obj !== "function")) return;
    const keys = _getOwnPropertyNames(obj).concat(_getOwnPropertySymbols(obj));
    for (let i = 0; i < keys.length; i++) {
      const k = keys[i];
      if (k === "__proto__" || k === "prototype") continue;
      const desc = _getOwnPropertyDescriptor(obj, k);
      if (!desc || !desc.configurable || !("value" in desc) || !desc.writable) continue;
      const val = desc.value;
      const enumerable = !!desc.enumerable;
      try {
        _defineProperty(obj, k, {
          enumerable,
          configurable: false,
          get() { return val; },
          set(next) {
            if (this === obj) {
              throw new TypeError("Cannot assign to read-only built-in prototype property");
            }
            _defineProperty(this, k, {
              value: next,
              writable: true,
              enumerable: true,
              configurable: true,
            });
          },
        });
      } catch (_) {}
    }
    try { _freeze(obj); } catch (_) {}
  }

  const protosToLock = [
    Object.prototype,
    Array.prototype,
    Function.prototype,
    Promise.prototype,
    String.prototype,
    Number.prototype,
    Boolean.prototype,
    RegExp.prototype,
    Date.prototype,
    Map.prototype,
    Set.prototype,
    Error.prototype,
    TypeError.prototype,
    RangeError.prototype,
    SyntaxError.prototype,
    JSON,
    Math,
  ];
  for (let i = 0; i < protosToLock.length; i++) {
    enableOverride(protosToLock[i]);
  }

  const toolList = _parse(${JsonPrimitive(toolEntriesJson)});
  const reservedNames = new Set(_parse(${JsonPrimitive(reservedJson)}));
  const byJsName = _create(null);
  const byAnyName = _create(null);
  const allJsNames = [];
  for (let i = 0; i < toolList.length; i++) {
    const item = toolList[i];
    byJsName[item.name] = item;
    byAnyName[item.name] = item;
    byAnyName[item.originalName] = item;
    byAnyName[item.stableId] = item;
    allJsNames.push(item.name);
  }

  function levenshtein(a, b) {
    const m = a.length;
    const n = b.length;
    if (m === 0) return n;
    if (n === 0) return m;
    const prev = new Array(n + 1);
    const curr = new Array(n + 1);
    for (let j = 0; j <= n; j++) prev[j] = j;
    for (let i = 1; i <= m; i++) {
      curr[0] = i;
      const ca = a.charCodeAt(i - 1);
      for (let j = 1; j <= n; j++) {
        const cost = ca === b.charCodeAt(j - 1) ? 0 : 1;
        const del = prev[j] + 1;
        const ins = curr[j - 1] + 1;
        const sub = prev[j - 1] + cost;
        curr[j] = del < ins ? (del < sub ? del : sub) : (ins < sub ? ins : sub);
      }
      for (let j = 0; j <= n; j++) prev[j] = curr[j];
    }
    return prev[n];
  }

  function normalizeHintName(name) {
    return _String(name).replace(/([a-z0-9])([A-Z])/g, "$1_$2").toLowerCase().replace(/[^a-z0-9]+/g, "_");
  }

  function suggestTool(missing) {
    const rawTarget = _String(missing).toLowerCase();
    const normTarget = normalizeHintName(missing);
    const compactTarget = normTarget.replace(/_/g, "");
    let best = null;
    let bestScore = 999;
    for (let i = 0; i < allJsNames.length; i++) {
      const cand = allJsNames[i];
      const normCand = normalizeHintName(cand);
      const compactCand = normCand.replace(/_/g, "");
      if (compactTarget.length >= 3 && (compactCand.indexOf(compactTarget) >= 0 || compactTarget.indexOf(compactCand) >= 0)) {
        const diff = Math.abs(compactCand.length - compactTarget.length);
        if (diff * 0.1 < bestScore) {
          bestScore = diff * 0.1;
          best = cand;
        }
        continue;
      }
      const d = levenshtein(rawTarget, cand.toLowerCase());
      if (d < bestScore) {
        bestScore = d;
        best = cand;
      }
    }
    if (best !== null && bestScore <= Math.max(3, Math.floor(rawTarget.length / 2))) {
      return " Did you mean tools." + best + "?";
    }
    return " Use searchTools(query) or inspect ALL_TOOLS to find available tool names.";
  }

  function safeJsonStringify(value) {
    if (value === undefined) return "{}";
    const s = _stringify(value);
    return s === undefined ? "{}" : s;
  }

  function formatDisplayValue(value) {
    if (typeof value === "string") return value;
    if (value === undefined) return "undefined";
    if (value === null) return "null";
    if (typeof value === "object") {
      try {
        const s = _stringify(value, null, 2);
        if (s !== undefined) return s;
      } catch (_) {}
    }
    return _String(value);
  }

  function invokeHostTool(stableId, args) {
    const argsObj = args === undefined ? {} : args;
    const argsJson = safeJsonStringify(argsObj);
    const reservation = _reserve(stableId, argsJson);
    if (typeof reservation !== "string" || reservation.slice(0, 3) !== "OK:") {
      const msg = typeof reservation === "string" && reservation.slice(0, 4) === "ERR:"
        ? reservation.slice(4)
        : "Tool invocation rejected";
      return _Promise.reject(new _Error(msg));
    }
    const seq = reservation.slice(3);
    return _invoke(seq, stableId, argsJson).then((raw) => {
      if (typeof raw !== "string") return raw;
      const env = _parse(raw);
      if (env && env.ok === true) {
        return env.value;
      }
      const errMsg = (env && typeof env.error === "string") ? env.error : "Tool call failed";
      const err = new _Error(errMsg);
      if (env && env.code) err.code = env.code;
      if (env && env.locked === true) err.locked = true;
      throw err;
    });
  }

  const toolsTarget = _create(null);
  for (let i = 0; i < toolList.length; i++) {
    const item = toolList[i];
    if (reservedNames.has(item.name)) continue;
    const fn = function(args) {
      return invokeHostTool(item.stableId, args);
    };
    _freeze(fn);
    toolsTarget[item.name] = fn;
  }
  _freeze(toolsTarget);

  const toolsProxy = new Proxy(toolsTarget, {
    get(target, prop) {
      if (typeof prop === "symbol") return undefined;
      if (reservedNames.has(prop)) return undefined;
      if (_hasOwn.call(target, prop)) return target[prop];
      if (byAnyName[prop]) {
        const mapped = byAnyName[prop];
        return function(args) { return invokeHostTool(mapped.stableId, args); };
      }
      throw new _Error("Unknown tool: tools." + _String(prop) + "." + suggestTool(prop));
    },
    set() { throw new TypeError("tools is read-only"); },
    deleteProperty() { throw new TypeError("tools is read-only"); },
  });

  function callTool(name, args) {
    if (typeof name !== "string" || name.trim() === "") {
      return _Promise.reject(new _Error("callTool(name, args) requires a non-empty string tool name"));
    }
    const item = byAnyName[name.trim()];
    if (!item) {
      return _Promise.reject(new _Error("Unknown tool: " + name + "." + suggestTool(name)));
    }
    return invokeHostTool(item.stableId, args);
  }

  function text(value) {
    const err = _output("text", formatDisplayValue(value));
    if (err) throw new _Error(err);
  }

  function image(refOrDataUrl) {
    const payload = typeof refOrDataUrl === "string"
      ? _stringify({ dataUrl: refOrDataUrl })
      : safeJsonStringify(refOrDataUrl);
    const err = _output("image", payload);
    if (err) throw new _Error(err);
  }

  const consoleObj = _create(null);
  const levels = ["log", "info", "warn", "error", "debug"];
  for (let i = 0; i < levels.length; i++) {
    const level = levels[i];
    consoleObj[level] = function(...args) {
      const parts = [];
      for (let j = 0; j < args.length; j++) {
        const a = args[j];
        if (typeof a === "string") parts.push(a);
        else {
          try {
            const s = _stringify(a);
            parts.push(s === undefined ? _String(a) : s);
          } catch (_) {
            parts.push(_String(a));
          }
        }
      }
      const err = _console(level, parts.join(" "));
      if (err) throw new _Error(err);
    };
  }
  _freeze(consoleObj);

  const EXIT_SENTINEL = _freeze({ __cmExitSentinel: true });
  function exit() {
    _exit();
    throw EXIT_SENTINEL;
  }

  function store(key, value) {
    if (typeof key !== "string" || key.length === 0) {
      throw new _Error("store(key, value) requires a non-empty string key");
    }
    const isDelete = value === undefined;
    const encoded = isDelete ? "" : _stringify(value);
    if (!isDelete && encoded === undefined) {
      throw new _Error("store(key, value) value must be JSON-serializable");
    }
    const err = _store(key, isDelete ? "1" : "0", encoded || "");
    if (err) throw new _Error(err);
  }

  function load(key) {
    if (typeof key !== "string" || key.length === 0) {
      throw new _Error("load(key) requires a non-empty string key");
    }
    const raw = _load(key);
    if (raw === null || raw === undefined) return undefined;
    return _parse(raw);
  }

  const frozenAllTools = _freeze(toolList.map((t) => _freeze({
    name: t.name,
    originalName: t.originalName,
    namespace: t.namespace,
    description: t.description,
  })));

  function searchTools(query, options) {
    const q = typeof query === "string" ? query : "";
    const opts = options && typeof options === "object" ? options : {};
    return _discover("search", _stringify({
      query: q,
      limit: typeof opts.limit === "number" ? opts.limit : 8,
      namespace: typeof opts.namespace === "string" ? opts.namespace : null,
    })).then((raw) => _parse(raw));
  }

  function describeTool(name) {
    return _discover("tool", _stringify({ name: _String(name || "") })).then((raw) => _parse(raw));
  }

  function describeNamespace(name) {
    return _discover("namespace", _stringify({ name: _String(name || "") })).then((raw) => _parse(raw));
  }

  function defineReadOnlyGlobal(name, value) {
    _defineProperty(globalThis, name, {
      value,
      writable: false,
      enumerable: true,
      configurable: false,
    });
  }

  defineReadOnlyGlobal("tools", toolsProxy);
  defineReadOnlyGlobal("callTool", _freeze(callTool));
  defineReadOnlyGlobal("text", _freeze(text));
  defineReadOnlyGlobal("image", _freeze(image));
  defineReadOnlyGlobal("console", consoleObj);
  defineReadOnlyGlobal("exit", _freeze(exit));
  defineReadOnlyGlobal("store", _freeze(store));
  defineReadOnlyGlobal("load", _freeze(load));
  defineReadOnlyGlobal("ALL_TOOLS", frozenAllTools);
  defineReadOnlyGlobal("searchTools", _freeze(searchTools));
  defineReadOnlyGlobal("describeTool", _freeze(describeTool));
  defineReadOnlyGlobal("describeNamespace", _freeze(describeNamespace));

  function formatError(err) {
    if (err === EXIT_SENTINEL) return "";
    if (err && typeof err === "object") {
      const msg = typeof err.message === "string" ? err.message : _String(err);
      const stack = typeof err.stack === "string" ? err.stack : "";
      if (stack && stack.indexOf(msg) >= 0) return stack;
      return stack ? (msg + "\n" + stack) : msg;
    }
    return _String(err);
  }

  _defineProperty(globalThis, "__cmRun", {
    value: function(fn) {
      delete globalThis.__cmRun;
      try { _freeze(globalThis); } catch (_) {}
      let p;
      try {
        p = fn();
      } catch (syncErr) {
        if (syncErr === EXIT_SENTINEL) {
          _done("exit", "");
        } else {
          _done("error", formatError(syncErr));
        }
        return;
      }
      _Promise.resolve(p).then(
        (val) => {
          if (val !== undefined) {
            const outErr = _output("return", formatDisplayValue(val));
            if (outErr) {
              _done("error", outErr);
              return;
            }
          }
          _done("ok", "");
        },
        (err) => {
          if (err === EXIT_SENTINEL) {
            _done("exit", "");
          } else {
            _done("error", formatError(err));
          }
        },
      );
    },
    writable: false,
    enumerable: false,
    configurable: true,
  });
})();
        """.trimIndent()
    }

    /**
     * Wraps parsed user code so line 1 of [executableCode] aligns 1:1 with line 1 of `codemode.js`.
     */
    fun wrapUserCode(executableCode: String): String =
        "\"use strict\"; void __cmRun(async () => {$executableCode\n});"
}
