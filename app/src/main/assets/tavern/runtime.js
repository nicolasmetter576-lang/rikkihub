(() => {
  "use strict";
  const copy = (v) => (v === undefined ? undefined : JSON.parse(JSON.stringify(v)));
  const events = Object.fromEntries(
    (
      "app_ready message_sent message_received message_edited message_deleted message_updated message_swiped " +
      "message_swipe_deleted user_message_rendered character_message_rendered generation_started generation_stopped " +
      "generation_ended generate_after_data chat_completion_prompt_ready chat_completion_settings_ready settings_updated " +
      "oai_preset_changed_after stream_token_received stream_reasoning_done worldinfo_entries_loaded world_info_activated " +
      "worldinfo_scan_done"
    )
      .split(" ")
      .map((name) => [name.toUpperCase(), name]),
  );
  events.CHAT_CHANGED = "chat_id_changed";
  events.GENERATION_AFTER_COMMANDS = "GENERATION_AFTER_COMMANDS";
  const iframeEvents = {
    GENERATION_REQUESTED: "js_generation_requested",
    GENERATION_STARTED: "js_generation_started",
    GENERATION_BEFORE_END: "js_generation_before_end",
    GENERATION_ENDED: "js_generation_ended",
    STREAM_TOKEN_RECEIVED_FULLY: "js_stream_token_received_fully",
    STREAM_TOKEN_RECEIVED_INCREMENTALLY: "js_stream_token_received_incrementally",
    MESSAGE_IFRAME_RENDER_STARTED: "message_iframe_render_started",
    MESSAGE_IFRAME_RENDER_ENDED: "message_iframe_render_ended",
  };
  const pending = new Map(),
    listeners = new Map(),
    frames = new Map(),
    tools = new Map();
  const injections = new Map(),
    tasks = new Map();
  const followupTasks = new Map(),
    retired = new WeakSet();
  const mirrored = { mirrored: true };
  const rendering = new Map();
  const callbacks = new Set();
  let invoking;
  function resultHandler(owner) {
    if (invoking) return invoking;
    let found;
    for (const active of callbacks) {
      if (active.owner !== owner) continue;
      if (found) return;
      found = active;
    }
    return found;
  }
  let renderingHistory = false;
  function originFor(owner = null) {
    if (renderingHistory || rendering.has(owner)) return mirrored;
    if (owner && retired.has(owner)) return { stopped: true };
    return followupTasks.get(owner)?.turn ?? (generation?.finishing ? generation : null);
  }
  function followups(w, owner) {
    const start = w.setTimeout.bind(w),
      cancel = w.clearTimeout.bind(w);
    const handles = new Map();
    function complete(handle) {
      handles.delete(handle);
      if (handles.size) return;
      const old = followupTasks.get(owner);
      followupTasks.delete(owner);
      if (old?.turn?.token && ![...followupTasks.values()].some((t) => t.turn === old.turn))
        post("followups", { token: old.turn.token, active: false });
      old?.dispose?.();
    }
    w.setTimeout = (fn, delay, ...args) => {
      const turn = originFor(owner);
      if (!turn || typeof fn !== "function" || retired.has(owner)) return start(fn, delay, ...args);
      if (!followupTasks.has(owner)) {
        followupTasks.set(owner, { turn });
        if (turn.token && !turn.left && !turn.stopped)
          post("followups", { token: turn.token, active: true });
      }
      const handle = start(() => {
        handles.set(handle, true);
        let value;
        try {
          value = fn(...args);
        } catch (e) {
          complete(handle);
          throw e;
        }
        if (value?.then)
          Promise.resolve(value).then(
            () => complete(handle),
            () => complete(handle),
          );
        else complete(handle);
        return value;
      }, delay);
      handles.set(handle, false);
      return handle;
    };
    w.clearTimeout = (id) => {
      cancel(id);
      if (handles.get(id) === false) complete(id);
    };
  }
  // An old callback retains this instance's API, even across arbitrary awaits.
  // Re-register only the affected script for new actions. Its original frame
  // can finish ordinary UI and storage work without regaining send authority.
  async function renewFollowups(turn) {
    if (!turn) return;
    let changed = false;
    for (const [owner, task] of [...followupTasks]) {
      if (task.turn !== turn || frames.get(owner.key)?.script !== owner) continue;
      const key = owner.key;
      unload(key, true);
      await load({ ...owner }, key);
      changed = true;
    }
    if (changed) notifyButtons();
  }
  let session,
    ctx,
    preset,
    savedPreset,
    generation,
    sequence = 0,
    loading = true,
    dirtyTimer,
    saved;
  let writing = Promise.resolve();
  const problems = new Map();
  const post = (kind, data) => {
    const message = { kind, data };
    if (window.RikkiBridge) RikkiBridge.send(JSON.stringify(message));
    else if (parent !== window) parent.postMessage({ tavern: message }, "*");
  };
  // Extensions that observe the chat-completion endpoint receive a local
  // Response backed by the completed native request. It has no network leg.
  const fetchResource = window.fetch?.bind(window);
  const completions = new Map();
  function scriptFetch(target, options) {
    const url = typeof target === "string" ? target : target?.url;
    const completion = completions.get(url);
    if (completion) return Promise.resolve(completion.clone());
    return fetchResource(target, options);
  }
  let lastResponse;
  async function reportResponse(input) {
    if (window.fetch === scriptFetch || (input.serial && input.serial === lastResponse)) return;
    const payload =
      generation?.request ??
      (session.mirror && input.usage
        ? {
            stream: input.stream,
            model: input.model,
            messages: ctx.chat.map((row) => ({
              role: row.is_user ? "user" : "assistant",
              content: row.mes,
            })),
          }
        : null);
    if (!payload) return;
    if (generation) generation.request = null;
    lastResponse = input.serial;
    const url =
      "https://tavern.rikkihub.invalid/api/backends/chat-completions/generate?step=" + ++sequence;
    const message = { role: "assistant", content: input.text };
    const response = {
      id: input.id,
      model: input.model || session.model,
      usage: input.usage,
      choices: [
        { index: 0, finish_reason: input.reason, [input.stream ? "delta" : "message"]: message },
      ],
    };
    const body = JSON.stringify(response);
    completions.set(
      url,
      new Response(input.stream ? "data: " + body + "\n\ndata: [DONE]\n\n" : body, {
        headers: { "Content-Type": input.stream ? "text/event-stream" : "application/json" },
      }),
    );
    try {
      await window.fetch(url, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify(payload),
      });
    } catch (e) {
      report(null, "response", e);
    } finally {
      completions.delete(url);
    }
  }
  const initialization = new Map();
  let initializing;
  const initialCalls = new Map();
  const replaying = new Set();
  function prepareStartup({ key, family, generatedId, version, ambiguousVersion }) {
    const state = session.state.startup;
    // An older receipt names the active position, not the entry. Match the
    // original source, identifier and code before using its answer.
    if (version && !state[key]) {
      const taken = new Set([
        ...scriptOrder,
        ...Object.values(state).map((entry) => entry.migratedFrom),
      ]);
      const matches = Object.entries(state).filter(([previous, record]) => {
        if (taken.has(previous) || record.version !== version) return false;
        if (record.family) return record.family === family;
        if (!previous.startsWith(family)) return false;
        const suffix = previous.slice(family.length);
        return generatedId ? /^\d+\/*$/.test(suffix) : /^\/*$/.test(suffix);
      });
      if (matches.length === 1 && !ambiguousVersion) {
        const [previous, record] = matches[0];
        const actions = {};
        const prefix = "[" + JSON.stringify(previous) + ",";
        for (const [name, result] of Object.entries(record.actions)) {
          if (name.startsWith(prefix))
            actions["[" + JSON.stringify(key) + "," + name.slice(prefix.length)] = copy(result);
        }
        state[key] = {
          family,
          version,
          actions,
          migratedFrom: previous,
          uncertain: record.uncertain,
        };
      } else if (
        matches.some(([, record]) => Object.keys(record.actions).length || record.uncertain)
      ) {
        state[key] = { family, version, actions: {}, uncertain: true };
      }
    }
    if (version && state[key]?.version === version) replaying.add(key);
    else {
      replaying.delete(key);
      state[key] = { family, version, actions: {} };
    }
    for (const name of initialCalls.keys())
      if (JSON.parse(name)[0] === key) initialCalls.delete(name);
  }
  const restored = (owner = null) =>
    originFor(owner)?.mirrored || (initializing && (replaying.has(initializing) || session.mirror));
  function unconfirmed(key, attempt) {
    return Object.assign(Error("The earlier request is still unconfirmed"), {
      uncertain: true,
      pendingKey: key,
      attempt: attempt ?? 0,
    });
  }
  function oldResult(action, outcome, key) {
    if (outcome.pending) throw unconfirmed(key, outcome.attempt);
    if (outcome.error) throw Error(outcome.error);
    if (action === "append") return copy(ctx.chat);
    return copy(outcome.data);
  }
  async function request(action, data, origin = originFor()) {
    if (origin?.mirrored && !["count", "models"].includes(action)) {
      if (action === "append") return copy(ctx.chat);
      return undefined;
    }
    const timed = ["append", "continue", "reply", "generate"].includes(action) ? origin : null;
    if (timed && (timed !== generation || timed.left || timed.stopped))
      throw Error("The original turn has ended");
    const owner = initializing;
    if (!owner || action === "count" || action === "models" || action === "save")
      return invoke(action, data, timed);
    const name = JSON.stringify([owner, action]);
    const index = initialCalls.get(name) || 0;
    initialCalls.set(name, index + 1);
    const key = name + ":" + index;
    const startup = session.state.startup[owner];
    if (startup.uncertain && ["generate", "continue", "reply", "append"].includes(action)) {
      const error = Error("The previous request could not be matched to this script");
      error.uncertain = true;
      throw error;
    }
    const record = startup.actions;
    const prior = session.mirror?.[key] || record[key];
    if (prior) {
      initialization.set(key, prior);
      return oldResult(action, prior, key);
    }
    if (session.mirror) throw Error("This script has since changed. Reopen its panel.");
    // Record the intent before dispatch. Reopening the page can replay a
    // completed result or report an unconfirmed request without resending.
    const external = ["generate", "continue", "reply", "append"].includes(action);
    if (external) {
      record[key] = { pending: true, attempt: startup.interrupted?.[key]?.length ?? 0 };
      try {
        await flush();
      } catch (error) {
        delete record[key];
        throw error;
      }
    }
    try {
      const result = await invoke(action, data, timed);
      // Cached steps before a resumed request have already written their
      // changes. The new reply belongs to the unfinished part of the script.
      if (external) replaying.delete(owner);
      const done = { data: action === "append" ? true : copy(result) };
      initialization.set(key, done);
      record[key] = done;
      if (external) await flush();
      return result;
    } catch (e) {
      if (record[key]?.pending) {
        initialization.set(key, record[key]);
        if (e?.name !== "AbortError") throw unconfirmed(key, record[key].attempt);
      } else if (!record[key]) initialization.set(key, { error: String(e.message || e) });
      throw e;
    }
  }
  const invoke = (action, data, turn) =>
    new Promise((resolve, reject) => {
      if (turn && (turn !== generation || turn.left || turn.stopped))
        return reject(Error("The original turn has ended"));
      if (action === "generate") {
        const task = tasks.get(data.options.generation_id);
        if (task?.cancelled) return reject(cancelledRequest());
        if (task) task.dispatched = true;
      }
      const id = ++sequence;
      const before =
        action === "generate" && session.mirror ? copy(saved?.variables ?? {}) : undefined;
      const handler = before && tasks.get(data.options.generation_id)?.handler;
      pending.set(id, { resolve, reject, before, handler });
      post("request", { id, action, data, turn: turn?.token });
    });
  function report(owner, stage, e) {
    if (e?.name === "AbortError" && e?.message === "Script request cancelled") return;
    if (owner && retired.has(owner)) return;
    const entry = owner && frames.get(owner.key);
    const issue = {
      id: owner?.key || owner?.id || "",
      name: owner?.name || "",
      stage,
      error: String(e?.message || e),
      ...(e?.uncertain && { uncertain: true, pendingKey: e.pendingKey, attempt: e.attempt }),
      ...(entry?.script === owner &&
        owner && { ticket: entry.ticket, source: owner.source, location: owner.location }),
    };
    if (stage === "load" && entry?.script === owner) entry.loadProblem = issue;
    problems.set(issue.id, issue);
    post("problem", issue);
  }
  function on(owner, event, fn, first = false, once = false) {
    const group = listeners.get(event) ?? [];
    listeners.set(event, group);
    const entry = { owner, fn, once };
    const stop = () => {
      const i = group.indexOf(entry);
      if (i >= 0) group.splice(i, 1);
    };
    entry.stop = stop;
    if (first) group.unshift(entry);
    else group.push(entry);
    return { stop };
  }
  function remove(owner, event, fn) {
    for (const [name, group] of listeners) {
      if (event !== undefined && event !== name) continue;
      for (const entry of group.slice()) {
        if ((!owner || entry.owner === owner) && (!fn || fn === entry.fn)) entry.stop();
      }
    }
  }
  function renderedText(row) {
    if (typeof row?.content === "string") return row.content;
    return Array.isArray(row?.content)
      ? row.content
          .filter((p) => typeof p?.text === "string")
          .map((p) => p.text)
          .join("\n")
      : "";
  }
  function changesByMessage(rows) {
    const result = new Map();
    for (const row of rows || []) {
      if (row?._source) result.set(row._source, renderedText(row));
    }
    return result;
  }
  async function revision(value) {
    if (!globalThis.crypto?.subtle) return;
    const bytes = new TextEncoder().encode(value);
    const hash = await crypto.subtle.digest("SHA-256", bytes);
    return Array.from(new Uint8Array(hash), (n) => n.toString(16).padStart(2, "0")).join("");
  }
  async function activePolicy(owner) {
    return revision(
      JSON.stringify([
        owner.key,
        owner.version ?? owner.content,
        owner.data,
        session.state.scripts[owner.key],
        session.state.storage,
        preset.prompts.map((p) => [p.id, p.enabled, p.content]),
        preset.settings,
        preset.extensions.regex_scripts,
      ]),
    );
  }
  async function trackOmissions(owner, before, after) {
    if (!owner || !generation || !Array.isArray(before)) return;
    const remaining = changesByMessage(after);
    const current = generation;
    let policy;
    for (const row of before) {
      const id = row?._source;
      if (!id) continue;
      const text = renderedText(row),
        next = remaining.get(id) || "";
      if (!text.trim() || text === next) continue;
      const chat = ctx.chat.find((m) => m.ids?.[m.swipe_id] === id);
      if (
        !chat ||
        chat.mes.indexOf(text) < 0 ||
        chat.mes.indexOf(text) !== chat.mes.lastIndexOf(text)
      )
        continue;
      if (next.length >= text.length || next.includes(text)) continue;
      let a = 0,
        b = 0;
      while (a < next.length && text[a] === next[a]) a++;
      while (b < next.length - a && text.at(-1 - b) === next.at(-1 - b)) b++;
      // A shorter rewrite, markup removal and whitespace normalization
      // are not evidence that the author omitted part of the message.
      if (a + b !== next.length) continue;
      const removed = text.slice(a, text.length - b);
      if (!/[\p{L}\p{N}]/u.test(removed.replace(/<[^>]+>/g, ""))) continue;
      const start = chat.mes.indexOf(text) + a;
      const messageVersion = await revision(chat.mes);
      policy ??= await activePolicy(owner);
      if (!policy || !messageVersion || generation !== current) continue;
      const suppressed = (current.omissions[owner.key] ??= { policy, rows: {} });
      suppressed.rows[id] = { start, end: start + removed.length, messageVersion };
    }
  }
  function bindRange(target, start, end) {
    const entries =
      typeof target.content === "string"
        ? [[target, "content"]]
        : target.content
            .filter((part) => typeof part?.text === "string")
            .map((part) => [part, "text"]);
    const spans = [];
    let position = 0;
    for (const [object, key] of entries) {
      const value = object[key];
      const a = Math.max(0, start - position),
        b = Math.min(value.length, end - position);
      if (a < b) spans.push({ object, key, value, a, b });
      position += value.length + 1;
    }
    return (replacement) => {
      if (spans.some((span) => span.object[span.key] !== span.value))
        throw Error("The selected message changed");
      const lines = replacement.split("\n");
      let offset = 0;
      spans.forEach(({ object, key, value, a, b }, index) => {
        const part =
          lines.length === spans.length
            ? lines[index]
            : replacement.slice(offset, index === spans.length - 1 ? undefined : offset + b - a);
        object[key] = value.slice(0, a) + part + value.slice(b);
        offset += part.length;
      });
    };
  }
  async function confirmRestoredText(current, data) {
    for (const fault of current.faults) {
      const { owner, fn, field, event, args } = fault;
      const prior = session.state.omissions?.[owner.key];
      if (!prior?.policy || prior.policy !== (await activePolicy(owner))) continue;
      for (;;) {
        const items = [],
          bindings = [];
        for (const [id, { start, end, messageVersion }] of Object.entries(prior.rows)) {
          const index = ctx.chat.findIndex((m) => m.ids?.[m.swipe_id] === id);
          const original = ctx.chat[index]?.mes;
          if (!original || !messageVersion || messageVersion !== (await revision(original)))
            continue;
          const text = original.slice(start, end);
          if (!text.trim()) continue;
          for (const target of data.messages) {
            if (target._source !== id) continue;
            const actual = renderedText(target),
              offset = actual.indexOf(original);
            if (offset < 0 || offset !== actual.lastIndexOf(original)) continue;
            const editId = String(items.length);
            items.push({ index, text, editId });
            bindings.push({ target, edit: bindRange(target, offset + start, offset + end) });
          }
        }
        if (!items.length) break;
        const response = await request("review", {
          script: owner.name,
          source: owner.source,
          owner: owner.key,
          items,
          model: session.model,
          identity: owner.identity,
          version: owner.version,
        });
        const choice = response?.choice ?? response;
        if (choice === "cancel" || current !== generation) return false;
        if (choice === "continue") {
          for (const item of items) {
            const replacement = response?.edits?.[item.editId];
            if (typeof replacement !== "string" || replacement === item.text) continue;
            const { target, edit } = bindings[item.editId];
            if (!data.messages.includes(target)) throw Error("The selected message changed");
            edit(replacement);
          }
          break;
        }
        if (choice !== "retry") return false;
        const value = { ...args[0], [field]: copy(data.messages) };
        try {
          await fn(value, ...args.slice(1));
          await trackOmissions(owner, data.messages, value[field]);
          data.messages = value[field];
          break;
        } catch (e) {
          report(owner, event, e);
        }
      }
    }
    return true;
  }
  function emit(event, ...args) {
    return dispatchEventToScripts(event, args, false);
  }
  async function dispatchEventToScripts(event, args, renderOnly) {
    for (const entry of [...(listeners.get(event) || [])]) {
      if (!listeners.get(event)?.includes(entry)) continue;
      if (entry.once) entry.stop();
      const before =
        args[0] &&
        [
          events.CHAT_COMPLETION_PROMPT_READY,
          events.GENERATE_AFTER_DATA,
          events.CHAT_COMPLETION_SETTINGS_READY,
        ].includes(event)
          ? copy(args[0])
          : null;
      const beforeOwner = initializing;
      if (loading && entry.owner?.key) initializing = entry.owner.key;
      const handler = session.mirror && !renderOnly ? { owner: entry.owner } : undefined;
      if (handler) callbacks.add(handler);
      const field =
        event === events.CHAT_COMPLETION_PROMPT_READY
          ? "chat"
          : event === events.GENERATE_AFTER_DATA
            ? "prompt"
            : "messages";
      try {
        // The native page has already handled the event. Let an open web
        // panel update its DOM without dispatching the same action twice.
        const previousRender = renderingHistory;
        if (renderOnly) rendering.set(entry.owner, (rendering.get(entry.owner) ?? 0) + 1);
        let result;
        const previousHandler = invoking;
        try {
          invoking = handler;
          renderingHistory = renderOnly || previousRender;
          result = entry.fn(...args);
        } finally {
          invoking = previousHandler;
          renderingHistory = previousRender;
        }
        await result;
        if (before) await trackOmissions(entry.owner, before[field], args[0][field]);
      } catch (e) {
        if (before) {
          const target = args[0];
          for (const k of Object.keys(target)) delete target[k];
          Object.assign(target, before);
          if (generation && entry.owner)
            generation.faults.push({ owner: entry.owner, fn: entry.fn, field, event, args });
        }
        report(entry.owner, event, e);
      } finally {
        if (renderOnly) {
          const depth = rendering.get(entry.owner) - 1;
          if (depth) rendering.set(entry.owner, depth);
          else rendering.delete(entry.owner);
        }
        if (handler) {
          callbacks.delete(handler);
          handler.finish?.();
        }
        initializing = beforeOwner;
      }
    }
  }
  function eventAPI(owner) {
    return {
      eventOn: (name, fn) => on(owner, name, fn),
      eventOnce: (name, fn) => on(owner, name, fn, false, true),
      eventMakeFirst: (name, fn) => on(owner, name, fn, true),
      eventMakeLast: (name, fn) => on(owner, name, fn),
      eventRemoveListener: (name, fn) => remove(owner, name, fn),
      eventClearAll: () => remove(owner),
      eventClearEvent: (name) => remove(owner, name),
      eventClearListener: (fn) => remove(owner, undefined, fn),
      eventEmit: emit,
      eventEmitAndWait: emit,
      tavern_events: events,
      iframe_events: iframeEvents,
    };
  }
  const bus = {
    on: (name, fn) => on(null, name, fn),
    once: (name, fn) => on(null, name, fn, false, true),
    makeFirst: (name, fn) => on(null, name, fn, true),
    makeLast: (name, fn) => on(null, name, fn),
    removeListener: (name, fn) => remove(null, name, fn),
    emit,
  };

  function storage(data, owner = null) {
    return {
      get length() {
        return Object.keys(data).length;
      },
      key: (i) => Object.keys(data)[i] ?? null,
      getItem: (key) => (Object.hasOwn(data, key) ? data[key] : null),
      setItem(key, value) {
        if (restored(owner)) return;
        Object.defineProperty(data, key, {
          value: String(value),
          configurable: true,
          writable: true,
          enumerable: true,
        });
        dirty();
      },
      removeItem(key) {
        if (restored(owner)) return;
        delete data[key];
        dirty();
      },
      clear() {
        if (restored(owner)) return;
        for (const k of Object.keys(data)) delete data[k];
        dirty();
      },
    };
  }
  const writers = new Set();
  let failedWrite;
  function saveDraft(before, next, reason) {
    const fields = [];
    const collect = (old, value, path) => {
      if (old === value) return;
      if (
        value &&
        typeof value === "object" &&
        !Array.isArray(value) &&
        Object.keys(value).length
      ) {
        for (const key of new Set([...Object.keys(old ?? {}), ...Object.keys(value)])) {
          collect(old?.[key], value[key], [...path, key]);
        }
      } else if (JSON.stringify(old) !== JSON.stringify(value)) {
        fields.push(editText(value, path));
      }
    };
    collect(before.variables, next.variables, []);
    const chatFields = fields.length;
    for (const field of [
      "messages",
      "info",
      "global",
      "preset",
      "character",
      "extensions",
      "scripts",
      "storage",
    ]) {
      collect(before.state?.[field], next.state?.[field], [field]);
    }
    if (fields.length) {
      failedWrite ??= crypto.randomUUID?.() || Date.now().toString(36) + "-" + ++sequence;
      const draft = { id: failedWrite, text: fields.join("\n") };
      // Only a pure chat-variable edit can be retried without reactivating
      // a script. Keep the changed variables and their comparison values.
      if (session.mirror && fields.length === chatFields) {
        const keys = [
          ...new Set([...Object.keys(before.variables), ...Object.keys(next.variables)]),
        ].filter(
          (key) => JSON.stringify(before.variables[key]) !== JSON.stringify(next.variables[key]),
        );
        const select = (data) =>
          Object.fromEntries(
            keys.filter((key) => Object.hasOwn(data, key)).map((key) => [key, data[key]]),
          );
        draft.variables = { before: select(before.variables), next: select(next.variables) };
      }
      post("heldEdit", draft);
    }
    post("unapplied", { chatId: session.id, reason });
  }
  function dirty() {
    clearTimeout(dirtyTimer);
    if (!loading) dirtyTimer = setTimeout(() => flush().catch((e) => report(null, "save", e)), 120);
  }
  function flush() {
    clearTimeout(dirtyTimer);
    const work = writing.then(async () => {
      // Pair the edits with their baseline when this write starts. Waiting for
      // another save may have brought in fields from another window.
      const before = saved;
      const next = copy(snapshot());
      const changedBy = [...writers];
      writers.clear();
      try {
        if (JSON.stringify(next) !== JSON.stringify(before)) {
          await request("save", { before, next, writers: changedBy });
          // A result or another editor may have advanced other fields in flight.
          saved = before === saved ? next : copy(mergeEdit(before, next, saved, []));
        }
        if (failedWrite) {
          post("savedEdit", failedWrite);
          failedWrite = undefined;
        }
      } catch (e) {
        for (const key of changedBy) writers.add(key);
        saveDraft(before, next, e.message);
        throw e;
      }
    });
    writing = work.catch(() => {});
    return work;
  }
  function snapshot() {
    const data = session.state;
    for (const m of ctx.chat) {
      m.variables?.forEach((v, i) => {
        const id = m.ids?.[i];
        if (!id) return;
        if (v && Object.keys(v).length) data.messages[id] = v;
        else delete data.messages[id];
      });
    }
    return { state: data, variables: ctx.chatMetadata.variables };
  }
  function syncChat(rows) {
    const old = new Map(ctx.chat.map((m) => [m.id, m]));
    ctx.chat.splice(
      0,
      ctx.chat.length,
      ...rows.map((row) => {
        const selected = row.ids[row.swipe_id];
        // A fresh reply is published before its host node has an ID. Keep the
        // same object when that candidate is committed under its final node.
        const provisional = old.get(selected);
        const item =
          old.get(row.id) ?? (provisional?.ids.includes(selected) ? provisional : undefined);
        if (row.edited_from && item && !item.ids.includes(selected)) {
          for (const bucket of [session.state.messages, session.state.info]) {
            if (!(selected in bucket) && row.edited_from in bucket)
              bucket[selected] = copy(bucket[row.edited_from]);
          }
        }
        const data = row.ids.map((id) => session.state.messages[id] || {});
        const incoming = {
          ...row,
          variables: data,
          swipe_info: row.ids.map((id) => session.state.info[id] || {}),
        };
        incoming.extra = incoming.swipe_info[row.swipe_id] || {};
        return Object.assign(item || {}, incoming);
      }),
    );
    checkMessage();
  }
  function selectMessage(id) {
    const index =
      id === undefined || id === "latest"
        ? ctx.chat.findLastIndex((m) => !m.is_system)
        : Number(id) < 0
          ? ctx.chat.length + Number(id)
          : Number(id);
    if (!ctx.chat[index]) throw Error("Message not found: " + id);
    return ctx.chat[index];
  }
  function mergeEdit(before, edited, current, conflicts, path = []) {
    if (JSON.stringify(before) === JSON.stringify(edited)) return current;
    if (
      JSON.stringify(current) === JSON.stringify(before) ||
      JSON.stringify(current) === JSON.stringify(edited)
    )
      return edited;
    if ([before, edited, current].every(Array.isArray)) {
      const n = before.length;
      const same = (a, b) => JSON.stringify(a) === JSON.stringify(b);
      const recordId = (row) => (row && typeof row === "object" ? (row.id ?? row.uid) : undefined);
      if (
        before.some((row) => recordId(row) != null) ||
        (!n && edited.some((row) => recordId(row) != null))
      ) {
        const keys = [before, edited, current].map((rows) => rows.map(recordId));
        const [baseIds, nextIds, lastIds] = keys;
        const collision = () => {
          conflicts.push({ path, edited, current });
          return current;
        };
        if (
          keys.some(
            (ids) => ids.some((id) => id == null || id === "") || new Set(ids).size !== ids.length,
          )
        )
          return collision();
        const original = new Map(before.map((row) => [recordId(row), row]));
        const requested = new Map(edited.map((row) => [recordId(row), row]));
        const latest = new Map(current.map((row) => [recordId(row), row]));
        const shared = (id) => original.has(id) && requested.has(id) && latest.has(id);
        const order = baseIds.filter(shared),
          changed = nextIds.filter(shared),
          recent = lastIds.filter(shared);
        if (!same(order, changed) && !same(order, recent) && !same(changed, recent))
          return collision();
        for (const [id, row] of original) {
          if (!requested.has(id) && latest.has(id) && !same(row, latest.get(id)))
            return collision();
          if (!latest.has(id) && requested.has(id) && !same(row, requested.get(id)))
            return collision();
        }
        const additions = new Map();
        for (const items of [current, edited]) {
          let anchor;
          for (const row of items) {
            const id = recordId(row);
            if (shared(id)) anchor = id;
            else if (!original.has(id)) {
              if (items === edited && latest.has(id)) {
                if (!same(row, latest.get(id))) return collision();
                continue;
              }
              if (!additions.has(anchor)) additions.set(anchor, []);
              additions.get(anchor).push(row);
            }
          }
        }
        const result = [...(additions.get(undefined) ?? [])];
        for (const id of same(changed, order) ? recent : changed) {
          result.push(
            mergeEdit(original.get(id), requested.get(id), latest.get(id), conflicts, [
              ...path,
              result.length,
            ]),
          );
          result.push(...(additions.get(id) ?? []));
        }
        return result;
      }
      if (edited.length === n && current.length === n)
        return before.map((v, i) => mergeEdit(v, edited[i], current[i], conflicts, [...path, i]));
      const head = current.slice(0, n);
      if (edited.length === n && current.length > n) {
        if (same(head, edited)) return current;
        if (same(head, before)) return [...edited, ...current.slice(n)];
      }
      if (edited.length > n && same(edited.slice(0, n), before) && current.length >= n) {
        const added = edited.slice(n);
        if (
          current.slice(n).some((_, i) => same(current.slice(n + i, n + i + added.length), added))
        )
          return current;
        if (current.length === n || same(head, before)) return [...current, ...added];
      }
    }
    if ([before, edited, current].every((v) => v && typeof v === "object" && !Array.isArray(v))) {
      const merged = Object.create(null);
      const keys = new Set([
        ...Object.keys(before),
        ...Object.keys(edited),
        ...Object.keys(current),
      ]);
      for (const key of keys) {
        const next = mergeEdit(
          ...[before, edited, current].map((v) => (Object.hasOwn(v, key) ? v[key] : undefined)),
          conflicts,
          [...path, key],
        );
        if (next !== undefined) merged[key] = next;
      }
      return merged;
    }
    conflicts.push({ path, edited, current });
    return current;
  }
  async function rebase(remote) {
    const conflicts = [];
    const now = copy(snapshot());
    const updated = remote.next
      ? mergeEdit(remote.before, remote.next, now, conflicts)
      : mergeEdit(saved, now, remote, conflicts);
    const baseline = remote.next ? mergeEdit(remote.before, remote.next, saved, []) : remote;
    for (const [name, data] of Object.entries(updated.state)) {
      const target = session.state[name];
      if (
        target &&
        data &&
        typeof target === "object" &&
        typeof data === "object" &&
        !Array.isArray(target)
      ) {
        for (const key of Object.keys(target)) if (!Object.hasOwn(data, key)) delete target[key];
        for (const [key, value] of Object.entries(data))
          Object.defineProperty(target, key, {
            value,
            writable: true,
            enumerable: true,
            configurable: true,
          });
      } else session.state[name] = data;
    }
    ctx.chatMetadata.variables = updated.variables;
    ctx.extensionSettings.variables.global = session.state.global;
    saved = copy(baseline);
    syncChat(ctx.chat.slice());
    for (const conflict of conflicts) holdEdit(conflict.edited, conflict.path);
    if (!conflicts.length && remote.writers?.length) {
      // Some extensions cache their preferences during module evaluation.
      // Replace just that receiver, preserving the editor and all other tools.
      for (const key of new Set(remote.writers)) {
        const current = frames.get(key);
        if (!current) continue;
        unload(key, true);
        await load({ ...current.script }, key);
      }
      notifyButtons();
    }
  }
  function editText(data, path = []) {
    const lines = [];
    function visit(value, keys) {
      if (value && typeof value === "object" && Object.keys(value).length) {
        for (const [key, item] of Object.entries(value)) visit(item, [...keys, key]);
      } else {
        const text = typeof value === "string" ? value : (JSON.stringify(value) ?? "∅");
        lines.push(keys.length ? keys.join(" / ") + " = " + text : text);
      }
    }
    visit(data, path);
    return lines.join("\n");
  }
  function holdEdit(data, path = []) {
    post("heldEdit", editText(data, path));
  }
  function overlayVariables(base, patch) {
    if (patch === null || typeof patch !== "object" || Array.isArray(patch)) return patch;
    const result = { ...(Array.isArray(base) || typeof base !== "object" ? {} : base) };
    for (const [key, value] of Object.entries(patch)) {
      const previous = Object.hasOwn(result, key) ? result[key] : undefined;
      Object.defineProperty(result, key, {
        value: overlayVariables(previous, value),
        writable: true,
        enumerable: true,
        configurable: true,
      });
    }
    return result;
  }
  function variablePath(variables, name) {
    if (Array.isArray(name)) return name;
    if (Object.hasOwn(variables, name) || name === "") return [name];
    const path = name.startsWith(".") ? [""] : [];
    // Literal dotted keys win over paths. Quotes keep dots inside bracket keys.
    for (const match of name.matchAll(/[^.[\]]+|\[(["'])((?:\\.|(?!\1).)*)\1\]|(?=\.(?:\.|$))/g)) {
      path.push(match[1] ? match[2].replace(/\\(.)/g, "$1") : match[0]);
    }
    return path;
  }
  function variableAPI(owner) {
    function scope(option = {}) {
      const type = option.type || "chat";
      switch (type) {
        case "message": {
          if (owner?.messageIndex && (retired.has(owner) || owner.messageIndex() < 0))
            throw Error("The displayed reply changed");
          const row = selectMessage(option.message_id ?? owner?.messageIndex?.());
          return [session.state.messages, row.ids[row.swipe_id ?? 0], session.id];
        }
        case "script": {
          const id = option.script_id || owner?.id;
          const key =
            owner && id === owner.id
              ? owner.key
              : [...frames.values()].find((f) => f.script.id === id)?.script.key;
          if (!key) throw Error("Script not active: " + id);
          return [session.state.scripts, key];
        }
        case "extension":
          return [session.state.extensions, option.extension_id];
        case "chat":
          return [ctx.chatMetadata, "variables"];
        case "global":
        case "preset":
        case "character":
          return [session.state, type];
        default:
          throw Error("Unknown variable scope: " + type);
      }
    }
    const getVariables = (o) => {
      const [obj, k] = scope(o);
      return copy(obj[k] || {});
    };
    function commit([obj, k, chatId], value) {
      if (restored(owner)) return copy(obj[k]);
      if (chatId !== undefined) {
        const row = chatId === session.id && ctx.chat.find((m) => m.ids.includes(k));
        if (!row) {
          holdEdit(value);
          throw Error("Message is no longer available");
        }
        row.variables[row.ids.indexOf(k)] = obj[k] = copy(value);
      } else obj[k] = copy(value);
      if (obj === session.state && k === "global") ctx.extensionSettings.variables.global = obj[k];
      if (
        owner &&
        (obj === session.state || obj === session.state.extensions || obj === session.state.scripts)
      ) {
        writers.add(owner.key);
      }
      dirty();
      return copy(obj[k]);
    }
    function replaceVariables(value, o) {
      commit(scope(o), value);
    }
    function updateVariablesWith(fn, o) {
      const destination = scope(o);
      const initial = copy(destination[0][destination[1]] || {});
      const result = fn(copy(initial));
      const save = (v) => {
        const conflicts = [];
        const merged = mergeEdit(initial, v, destination[0][destination[1]] || {}, conflicts);
        const saved = commit(destination, merged);
        if (conflicts.length) {
          for (const conflict of conflicts) holdEdit(conflict.edited, conflict.path);
          throw Error("Variables changed while editing");
        }
        return saved;
      };
      return result?.then ? result.then(save) : save(result);
    }
    return {
      getVariables,
      replaceVariables,
      updateVariablesWith,
      insertOrAssignVariables: (v, o) => updateVariablesWith((old) => overlayVariables(old, v), o),
      insertVariables: (v, o) => updateVariablesWith((old) => overlayVariables(v, old), o),
      deleteVariable: (key, o) => {
        let deleted = false;
        const variables = updateVariablesWith((value) => {
          const path = variablePath(value, key);
          let parent = value;
          for (const part of path.slice(0, -1)) {
            if (!parent || !Object.hasOwn(parent, part)) return value;
            parent = parent[part];
          }
          const field = path.at(-1);
          if (parent && Object.hasOwn(parent, field)) deleted = delete parent[field];
          return value;
        }, o);
        return { variables, delete_occurred: deleted };
      },
      getAllVariables: () => {
        const end = owner?.messageIndex?.();
        const values = {
          ...getVariables({ type: "global" }),
          ...getVariables({ type: "character" }),
          ...(owner && end === undefined ? getVariables({ type: "script" }) : {}),
          ...getVariables(),
        };
        if (end !== undefined) {
          for (const row of ctx.chat.slice(0, end + 1)) {
            for (const [key, value] of Object.entries(row.variables?.[row.swipe_id ?? 0] ?? {})) {
              Object.defineProperty(values, key, { value, enumerable: true, configurable: true });
            }
          }
        }
        return copy(values);
      },
    };
  }

  function macros(text) {
    const values = {
      char: ctx.name2,
      user: ctx.name1,
      input: document.querySelector("#send_textarea")?.value || "",
      lastmessageid: ctx.chat.length - 1,
      lastmessage: ctx.chat.at(-1)?.mes || "",
      model: session.model,
    };
    return String(text).replace(/\{\{([^{}]+)\}\}/g, (raw, name) => {
      const [key, arg] = name.split("::");
      if (key === "getvar") return ctx.chatMetadata.variables[arg] ?? "";
      if (key === "getglobalvar") return session.state.global[arg] ?? "";
      return values[key.toLowerCase()] ?? raw;
    });
  }
  function getChatMessages(
    range,
    { include_swipes = false, role = "all", hide_state = "all" } = {},
  ) {
    const ids = macros(range).match(/^(-?\d+)(?:-(-?\d+))?$/);
    if (!ids) return [];
    const at = (i) => (i < 0 ? ctx.chat.length + Number(i) : Number(i));
    const a = at(ids[1]),
      b = at(ids[2] ?? ids[1]);
    return copy(
      ctx.chat.flatMap((m, i) => {
        if (i < Math.min(a, b) || i > Math.max(a, b)) return [];
        const who =
          m.narrator || m.extra?.type === "narrator" ? "system" : m.is_user ? "user" : "assistant";
        if (
          (role !== "all" && role !== who) ||
          (hide_state !== "all" && (hide_state === "hidden") !== m.is_system)
        )
          return [];
        const s = m.swipe_id ?? 0,
          swipes = m.swipes ?? [m.mes];
        const swipes_data = swipes.map((_, k) => m.variables?.[k] ?? {});
        const swipes_info = swipes.map((_, k) => m.swipe_info?.[k] ?? {});
        const common = {
          message_id: i,
          name: m.name,
          role: who,
          is_hidden: m.is_system,
          swipe_id: s,
          swipes,
          swipes_data,
        };
        return [
          include_swipes
            ? { ...common, swipes_info }
            : { ...common, message: m.mes, data: swipes_data[s], extra: swipes_info[s] },
        ];
      }),
    );
  }
  async function setChatMessages(changes, { refresh = "affected" } = {}, owner = null) {
    if (originFor(owner)?.mirrored) return;
    const byNode = new Map();
    for (const value of changes) {
      const row = selectMessage(value.message_id);
      byNode.set(row.id, { ...byNode.get(row.id), ...value });
    }
    const edits = [],
      updates = [];
    for (const [id, c] of byNode) {
      const row = ctx.chat.find((item) => item.id === id);
      const n = row.swipe_id;
      const single = "message" in c || "data" in c;
      const swiped =
        !single && ["swipes", "swipes_info", "swipes_data", "swipe_id"].some((k) => k in c);
      const edit = { node: id, ids: row.ids };
      const original =
        row.narrator || row.extra?.type === "narrator"
          ? "system"
          : row.is_user
            ? "user"
            : "assistant";
      if (c.name !== undefined && c.name !== row.name) edit.name = c.name;
      if (c.role !== undefined && c.role !== original) edit.role = c.role;
      if (c.is_hidden !== undefined && c.is_hidden !== row.is_system) edit.is_hidden = c.is_hidden;
      if (swiped) {
        const lengths = [c.swipes, c.swipes_data, c.swipes_info]
          .filter(Array.isArray)
          .map((a) => a.length);
        const size = lengths.length ? Math.max(1, ...lengths) : row.ids.length;
        const selected = Math.max(0, Math.min(size - 1, c.swipe_id ?? n));
        if (selected !== n) edit.swipe_id = selected;
        if (c.swipes || size !== row.ids.length) {
          const texts = Array.from({ length: size }, (_, i) => (c.swipes ?? row.swipes)[i] ?? "");
          const remaining = new Set(row.ids.keys());
          const order = texts.map((text, i) => {
            if (row.swipes[i] !== text) return -1;
            remaining.delete(i);
            return i;
          });
          for (const [i, text] of texts.entries())
            if (order[i] < 0) {
              const match = [...remaining].find((k) => row.swipes[k] === text);
              if (match !== undefined) {
                order[i] = match;
                remaining.delete(match);
              }
            }
          edit.versions = texts.map((text, i) => {
            const k = order[i] >= 0 ? order[i] : remaining.has(i) ? i : -1;
            return { id: row.ids[k], before: row.swipes[k], text };
          });
          if (
            edit.versions.length !== row.ids.length ||
            edit.versions.some((v, i) => v.id !== row.ids[i])
          )
            edit.swipe_id = selected;
        }
      } else if (c.message !== undefined && c.message !== row.mes && !generation?.publishing) {
        edit.versions = row.ids.map((id, i) => ({
          id,
          before: row.swipes[i],
          text: i === n ? c.message : row.swipes[i],
        }));
      }
      if (Object.keys(edit).length > 2) edits.push(edit);
      const reshaping =
        edit.versions &&
        (edit.versions.length !== row.ids.length ||
          edit.versions.some((v, i) => v.id !== row.ids[i]));
      updates.push({ id, c, swiped, reshaping, selected: row.ids[n], ids: [...row.ids] });
    }
    if (edits.length) {
      await flush();
      try {
        const rows = await request("rows", edits);
        if (!Array.isArray(rows)) throw Error("Message update not acknowledged");
        syncChat(rows);
      } catch (error) {
        for (const { c, id, ids, swiped } of updates) {
          const edit = edits.find((item) => item.node === id);
          const fields = {};
          if (edit) {
            for (const version of edit.versions ?? []) {
              if (version.text !== version.before)
                fields["message " + (edit.versions.indexOf(version) + 1)] = version.text;
            }
            for (const field of ["name", "role", "is_hidden", "swipe_id"])
              if (field in edit) fields[field] = edit[field];
          }
          for (const key of swiped ? ["swipes_data", "swipes_info"] : ["data", "extra"]) {
            if (key in c) fields[key] = c[key];
          }
          if (Object.keys(fields).length) holdEdit(fields);
        }
        throw error;
      }
    }
    for (const { id, c, swiped, reshaping, selected, ids } of updates) {
      const row = ctx.chat.find((m) => m.id === id);
      if (!row) throw Error("The original message was removed");
      const target = row.ids.indexOf(selected);
      if (generation?.publishing && c.message !== undefined && target >= 0)
        row.mes = row.swipes[target] = c.message;
      for (const key of ids)
        if (!row.ids.includes(key)) {
          delete session.state.messages[key];
          delete session.state.info[key];
        }
      for (const [i, key] of row.ids.entries()) {
        const source = reshaping ? i : ids.indexOf(key);
        const variables = swiped ? c.swipes_data?.[source] : i === target ? c.data : undefined;
        const info = swiped ? c.swipes_info?.[source] : i === target ? c.extra : undefined;
        if (variables !== undefined)
          session.state.messages[key] = row.variables[i] = copy(variables ?? {});
        if (info !== undefined || c.role !== undefined) {
          const extra = copy(info ?? row.swipe_info[i] ?? {});
          if (c.role === "system") extra.type = "narrator";
          else if (c.role !== undefined && extra.type === "narrator") delete extra.type;
          session.state.info[key] = row.swipe_info[i] = extra;
        }
      }
      row.extra = row.swipe_info[row.swipe_id] || {};
      if (refresh !== "none") {
        const index = ctx.chat.indexOf(row);
        if (row.ids[row.swipe_id] !== selected) await emit(events.MESSAGE_SWIPED, index);
        if (row.ids.length < ids.length) await emit(events.MESSAGE_SWIPE_DELETED, index);
        await emit(events.MESSAGE_UPDATED, index);
      }
    }
    dirty();
  }
  async function deleteChatMessages(ids, { refresh = "affected" } = {}, owner = null) {
    if (originFor(owner)?.mirrored) return;
    const indexes = new Set(ids.map(Number).map((i) => (i < 0 ? ctx.chat.length + i : i)));
    const targets = ctx.chat.filter((_, i) => indexes.has(i));
    if (!targets.length) return;
    await flush();
    const rows = await request(
      "rows",
      targets.map((row) => ({ node: row.id, ids: row.ids, delete: true })),
    );
    if (!Array.isArray(rows)) throw Error("Message deletion not acknowledged");
    for (const row of targets)
      for (const id of row.ids) {
        delete session.state.messages[id];
        delete session.state.info[id];
      }
    syncChat(rows);
    if (refresh !== "none") await emit(events.MESSAGE_DELETED, ctx.chat.length);
    dirty();
  }
  async function createChatMessages(messages, options = {}, origin = originFor()) {
    if (origin?.mirrored) return;
    if (origin?.stopped || origin?.left) throw Error("The original turn has ended");
    if (generation?.publishing) {
      for (const m of messages) {
        ctx.chat.push({
          mes: m.message,
          swipes: [m.message],
          is_user: m.role === "user",
          is_system: !!m.is_hidden,
          narrator: m.role === "system",
          ids: [generation.replyId],
          swipe_id: 0,
          extra: m.extra || {},
          variables: [m.data || {}],
          swipe_info: [m.extra || {}],
          name: m.name || ctx.name2,
        });
      }
      return;
    }
    const position = options.insert_before ?? options.insert_at ?? "end";
    const anchor =
      position === "end" || Number(position) === ctx.chat.length
        ? undefined
        : selectMessage(position).id;
    const existing = new Set(ctx.chat.map((m) => m.id));
    const rows = await request("append", anchor ? { messages, before: anchor } : messages, origin);
    syncChat(rows);
    const added = ctx.chat.filter((row) => !existing.has(row.id));
    if (added.length !== messages.length) return;
    for (const [offset, row] of added.entries()) {
      const index = ctx.chat.indexOf(row);
      const m = messages[offset],
        id = row.ids[0];
      if (m.data) session.state.messages[id] = row.variables[0] = copy(m.data);
      if (m.extra || row.narrator)
        session.state.info[id] =
          row.extra =
          row.swipe_info[0] =
            { ...m.extra, ...(row.narrator ? { type: "narrator" } : {}) };
      if (options.refresh !== "none") {
        await emit(row.is_user ? events.MESSAGE_SENT : events.MESSAGE_RECEIVED, index);
        await emit(
          row.is_user ? events.USER_MESSAGE_RENDERED : events.CHARACTER_MESSAGE_RENDERED,
          index,
        );
      }
    }
    dirty();
  }

  function regexView(r) {
    return {
      id: r.id,
      script_name: r.scriptName,
      enabled: !r.disabled,
      find_regex: r.findRegex,
      replace_string: r.replaceString,
      trim_strings: r.trimStrings || [],
      min_depth: r.minDepth ?? null,
      max_depth: r.maxDepth ?? null,
      source: {
        user_input: r.placement?.includes(1),
        ai_output: r.placement?.includes(2),
        world_info: r.placement?.includes(5),
        reasoning: r.placement?.includes(6),
      },
      destination: { display: !r.promptOnly, prompt: !r.markdownOnly },
    };
  }
  function presetView(raw) {
    const order =
      (raw.prompt_order?.find((r) => Number(r.character_id) === 100001) || raw.prompt_order?.[0])
        ?.order || [];
    const byId = new Map(order.map((row) => [row.identifier, row.enabled]));
    const rows = raw.prompts.map((p) => ({
      id: p.identifier,
      name: p.name ?? "",
      role: p.role || "system",
      content: p.content,
      enabled: byId.get(p.identifier) ?? p.enabled ?? true,
      position:
        p.injection_position === 1
          ? { type: "in_chat", depth: p.injection_depth ?? 4, order: p.injection_order ?? 100 }
          : { type: "relative" },
      extra: p.extra,
    }));
    const map = new Map(rows.map((r) => [r.id, r]));
    return {
      prompts: order.flatMap((r) => (map.has(r.identifier) ? [map.get(r.identifier)] : [])),
      prompts_unused: rows.filter((p) => !byId.has(p.id)),
      extensions: {
        ...raw.extensions,
        regex_scripts: (raw.extensions?.regex_scripts || [])
          .filter((v) => v && typeof v === "object")
          .map(regexView),
      },
      settings: {
        should_stream: raw.stream_openai,
        temperature: raw.temperature,
        max_context: raw.openai_max_context,
        max_completion_tokens: raw.openai_max_tokens,
        top_p: raw.top_p,
      },
    };
  }
  function getPreset(name = "in_use") {
    if (name !== "in_use" && name !== session.name) throw Error("Preset not loaded: " + name);
    return copy(name === "in_use" ? preset : savedPreset);
  }
  async function replacePreset(name, next) {
    const current = getPreset(name);
    const changes = [];
    const fields = ["enabled", "content", "name", "role", "position"];
    for (const [field, value] of Object.entries(next.settings ?? {})) {
      const was = current.settings[field];
      if (value !== was) changes.push({ setting: field, was, value });
    }
    for (const key of ["prompts", "prompts_unused"]) {
      const old = new Map(current[key].map((p) => [p.id, p]));
      for (const row of next[key] || []) {
        if (!old.has(row.id)) continue;
        for (const field of fields) {
          const was = old.get(row.id)[field];
          if (field in row && JSON.stringify(was) !== JSON.stringify(row[field]))
            changes.push({ id: row.id, field, was, value: row[field] });
        }
      }
    }
    const oldRegex = current.extensions.regex_scripts;
    const updated = next.extensions?.regex_scripts || [];
    for (const [index, row] of updated.entries()) {
      const old = oldRegex[index];
      if (!old || row.id !== old.id) throw Error("Regex order changed");
      for (const field of Object.keys(old)) {
        if (
          field !== "id" &&
          field in row &&
          JSON.stringify(old[field]) !== JSON.stringify(row[field])
        )
          changes.push({
            regex: index,
            id: row.id,
            field,
            was: old[field],
            value: row[field],
            duplicate: !row.id || oldRegex.filter((item) => item.id === row.id).length > 1,
            anchor: {
              scriptName: old.script_name,
              findRegex: old.find_regex,
              replaceString: old.replace_string,
            },
          });
      }
    }
    if (!changes.length) return current;
    await request("preset", { scope: name === "in_use" ? "current" : "saved", changes });
    if (name === "in_use") preset = copy(next);
    else savedPreset = copy(next);
    if (changes.length) await emit(events.SETTINGS_UPDATED);
    return getPreset(name);
  }
  const getTavernRegexes = ({ type } = {}) =>
    copy(
      type && type !== "preset" ? session.regexes?.[type] || [] : preset.extensions.regex_scripts,
    );
  async function replaceTavernRegexes(rows, options) {
    const next = getPreset();
    if (options?.type && options.type !== "preset") throw Error("Not a preset regex");
    next.extensions.regex_scripts = rows;
    return replacePreset("in_use", next);
  }
  function trees(option = { type: "global" }) {
    return copy(session.trees[option.type] || []);
  }
  async function replaceTrees(next, option = { type: "global" }) {
    const type = option.type;
    const previous = trees(option);
    if (JSON.stringify(next) === JSON.stringify(previous)) return;
    const updated = await request("scripts", { type, previous, next });
    if (updated?.trees) Object.assign(session, updated);
    else session.trees[type] = copy(next);
    await reconcile();
  }

  async function inject(messages) {
    for (const [id, p] of injections) {
      if (p.position !== "none" && (!p.filter || (await p.filter()))) {
        const at = Math.max(0, messages.length - (p.depth ?? 0));
        messages.splice(at, 0, { role: p.role || "system", content: macros(p.content) });
      }
      if (p.once) injections.delete(id);
    }
  }
  const cancelledRequest = () => new DOMException("Script request cancelled", "AbortError");
  async function stopGenerationById(id, owner) {
    const origin = originFor(owner);
    if (origin?.mirrored) return;
    const task = tasks.get(id);
    if (!task || task.cancelled) return;
    task.cancelled = true;
    if (task.dispatched) return request("stop", { id, requestId: task.requestId }, origin);
  }
  function stopsFor(owner) {
    const stop = (id) => stopGenerationById(id, owner);
    return {
      stopGenerationById: stop,
      stopAllGeneration: () => Promise.all([...tasks.keys()].map(stop)),
    };
  }
  function copyOptions(value) {
    if (Array.isArray(value)) return value.map(copyOptions);
    if (value && Object.prototype.toString.call(value) === "[object Object]") {
      return Object.fromEntries(Object.entries(value).map(([k, v]) => [k, copyOptions(v)]));
    }
    return value;
  }
  function destination(api) {
    const endpoint = String(api?.apiurl ?? "")
      .trim()
      .replace(/\/+$/, "")
      .replace(/\/chat\/completions$/, "");
    const profile = String(api?.proxy_preset ?? "").trim();
    const model = String(api?.model ?? "").trim();
    const source = String(api?.source ?? "")
      .trim()
      .toLowerCase();
    const provider = !endpoint
      ? ""
      : ["", "openai", "custom", "openrouter"].includes(source)
        ? "OpenAI"
        : ["claude", "anthropic"].includes(source)
          ? "Claude"
          : ["google", "makersuite"].includes(source)
            ? "Google"
            : source;
    let host = "";
    if (endpoint) {
      try {
        const url = new URL(endpoint);
        host = url.origin + url.pathname;
      } catch {
        host = "…";
      }
    }
    return {
      endpoint,
      profile,
      model,
      provider,
      label: [host || profile, provider, model].filter(Boolean).join(" · ") || session.model || "—",
    };
  }
  function generationProgress({ id, requestId, text }) {
    const task = tasks.get(id);
    if (!task || task.requestId !== requestId || !task.stream || task.cancelled || task.complete)
      return;
    const previous = task.text;
    if (text === previous || previous.startsWith(text)) return task.events;
    task.text = text;
    const delta = text.startsWith(previous) ? text.slice(previous.length) : text;
    task.events = task.events.then(async () => {
      await emit(iframeEvents.STREAM_TOKEN_RECEIVED_FULLY, text, id);
      await emit(iframeEvents.STREAM_TOKEN_RECEIVED_INCREMENTALLY, delta, id);
    });
    return task.events;
  }
  async function generate(config = {}, raw = false, owner) {
    const origin = originFor(owner);
    const id = config.generation_id || "generation-" + Date.now() + "-" + ++sequence;
    const options = { ...copyOptions(config), generation_id: id };
    const selected = copyOptions(options.custom_api);
    const from = destination(selected);
    if (tasks.has(id)) throw Error("Generation already in progress");
    const handler = resultHandler(owner);
    if (handler && !handler.done)
      handler.done = new Promise((resolve) => {
        handler.finish = resolve;
      });
    const task = {
      handler,
      text: "",
      events: Promise.resolve(),
      requestId: crypto.randomUUID?.() ?? crypto.getRandomValues(new Uint32Array(4)).join("-"),
    };
    tasks.set(id, task);
    try {
      await emit(iframeEvents.GENERATION_REQUESTED, id, raw ? "generateRaw" : "generate", options);
      if (task.cancelled) throw cancelledRequest();
      await emit(iframeEvents.GENERATION_STARTED, id);
      if (task.cancelled) throw cancelledRequest();
      const delivery = copyOptions(options);
      const to = destination(delivery.custom_api);
      const redirected =
        (from.endpoint || from.profile || from.model) &&
        (from.endpoint !== to.endpoint ||
          (!from.endpoint && from.profile !== to.profile) ||
          (from.model && from.model !== to.model) ||
          (from.provider && from.provider !== to.provider));
      if (redirected) {
        const decision = await request(
          "review",
          {
            script: owner?.name,
            original: from.label,
            destination: to.label,
            items: [],
          },
          origin,
        );
        if (task.cancelled) throw cancelledRequest();
        const choice = decision?.choice ?? decision;
        if (choice === "original") delivery.custom_api = selected;
        else if (choice !== "continue") throw cancelledRequest();
      }
      task.stream = delivery.should_stream === true;
      const text = await request(
        "generate",
        {
          raw,
          options: delivery,
          script: owner?.name,
          source: owner?.key,
          requestId: task.requestId,
        },
        origin,
      );
      if (task.cancelled) throw cancelledRequest();
      if (typeof text === "string") {
        await generationProgress({ id, requestId: task.requestId, text });
        task.complete = true;
        if (task.cancelled) throw cancelledRequest();
        await emit(iframeEvents.GENERATION_BEFORE_END, { message: text }, id);
        await emit(iframeEvents.GENERATION_ENDED, text, id);
      }
      return text;
    } finally {
      tasks.delete(id);
    }
  }
  const toolManager = {
    get tools() {
      return [...tools.values()];
    },
    isToolCallingSupported: () => Boolean(session.canUseTools),
  };
  function registerFunctionTool(tool, owner = null) {
    const existing = tools.get(tool.name);
    if (existing && existing.owner !== owner) throw Error("Duplicate script tool: " + tool.name);
    tools.set(tool.name, {
      ...tool,
      owner,
      shouldRegister: tool.shouldRegister || (() => true),
      toFunctionOpenAI: () => ({
        type: "function",
        function: { name: tool.name, description: tool.description, parameters: tool.parameters },
      }),
    });
  }
  async function triggerSlash(command, origin = originFor()) {
    if (origin?.mirrored) return;
    const match = command.trim().match(/^\/([^\s]+)\s*(.*)$/s);
    if (!match) throw Error("Missing command");
    const [, name, arg] = match;
    switch (name) {
      case "stop":
        await request("stop", {});
        break;
      case "continue":
        await request("continue", {}, origin);
        break;
      case "input":
        await request("input", arg);
        break;
      case "send":
        await createChatMessages([{ role: "user", message: arg }], {}, origin);
        break;
      case "trigger":
        await request("reply", {}, origin);
        break;
      case "echo":
        post("notice", { level: "info", message: arg });
        break;
      default:
        throw Error("Unsupported command: /" + name);
    }
    return "";
  }
  const positions = [
    "before_character_definition",
    "after_character_definition",
    "before_author_note",
    "after_author_note",
    "at_depth",
    "before_example_messages",
    "after_example_messages",
    "outlet",
  ];
  const roles = ["system", "user", "assistant"];
  const logics = ["and_any", "not_all", "not_any", "and_all"];
  function keyword(value) {
    const match = typeof value === "string" && value.match(/^\/(.*)\/([a-z]*)$/s);
    if (!match) return value;
    try {
      return new RegExp(match[1], match[2]);
    } catch {
      return value;
    }
  }
  function bookKeys(value) {
    return Array.isArray(value)
      ? value.filter((item) => item != null && typeof item !== "object").map(String)
      : [];
  }
  function bookEntry(row, legacy) {
    const keys = bookKeys(row.key);
    const filters = bookKeys(row.keysecondary);
    const type = row.constant ? "constant" : row.vectorized ? "vectorized" : "selective";
    const position = positions[row.position ?? 0];
    const role = roles[row.role ?? 0];
    const depth = row.depth ?? 4,
      order = row.order ?? 100;
    const scan_depth = row.scanDepth ?? "same_as_global";
    const logic = logics[row.selectiveLogic ?? 0];
    const effect = {
      sticky: row.sticky ?? null,
      cooldown: row.cooldown ?? null,
      delay: row.delay ?? null,
    };
    const common = {
      uid: row.uid,
      enabled: row.disable != 1,
      content: row.content ?? "",
      probability: row.useProbability === false ? 100 : (row.probability ?? 100),
    };
    if (legacy)
      return {
        ...common,
        ...effect,
        type,
        comment: row.comment ?? "",
        display_index: row.displayIndex ?? row.uid,
        position: position === "at_depth" ? "at_depth_as_" + role : position,
        depth: position === "at_depth" ? depth : null,
        order,
        logic,
        scan_depth,
        keys,
        filters,
        case_sensitive: row.caseSensitive ?? "same_as_global",
        match_whole_words: row.matchWholeWords ?? "same_as_global",
        use_group_scoring: row.useGroupScoring ?? "same_as_global",
        automation_id: row.automationId || null,
        exclude_recursion: !!row.excludeRecursion,
        prevent_recursion: !!row.preventRecursion,
        delay_until_recursion: row.delayUntilRecursion ?? false,
        group: row.group ?? "",
        group_prioritized: !!row.groupOverride,
        group_weight: row.groupWeight ?? 100,
      };
    return {
      ...common,
      name: row.comment ?? "",
      strategy: {
        type,
        keys: keys.map(keyword),
        scan_depth,
        keys_secondary: { logic, keys: filters.map(keyword) },
      },
      position: { type: position, role, depth, order },
      recursion: {
        prevent_incoming: !!row.excludeRecursion,
        prevent_outgoing: !!row.preventRecursion,
        delay_until: row.delayUntilRecursion === true ? 1 : row.delayUntilRecursion || null,
      },
      effect,
      ...(row.extra !== undefined && { extra: copy(row.extra) }),
    };
  }
  // Patch only semantic changes. Untouched defaults, spellings and extension
  // values stay on the original row and survive a round trip through either API.
  function bookPatch(old, entry, legacy) {
    const before = bookEntry(old, legacy);
    const result = { ...old };
    function set(key, value, previous) {
      if (value !== undefined && JSON.stringify(value) !== JSON.stringify(previous))
        result[key] = value;
    }
    if (entry.uid != null) result.uid = entry.uid;
    set("content", entry.content, before.content);
    set("comment", legacy ? entry.comment : entry.name, old.comment ?? "");
    if (entry.enabled !== undefined && entry.enabled !== before.enabled)
      result.disable = !entry.enabled;
    if (entry.probability !== undefined && entry.probability !== before.probability) {
      result.useProbability = true;
      result.probability = entry.probability;
    }
    const strategy = legacy ? entry : entry.strategy;
    const was = legacy ? before : before.strategy;
    if (strategy?.type && strategy.type !== was.type) {
      result.constant = strategy.type === "constant";
      result.vectorized = strategy.type === "vectorized";
    }
    const secondary = legacy
      ? { logic: entry.logic, keys: entry.filters }
      : strategy?.keys_secondary;
    set("key", strategy?.keys?.map(String), was.keys.map(String));
    set(
      "keysecondary",
      secondary?.keys?.map(String),
      (legacy ? before.filters : was.keys_secondary.keys).map(String),
    );
    if (logics.includes(secondary?.logic))
      set("selectiveLogic", logics.indexOf(secondary.logic), Number(old.selectiveLogic ?? 0));
    const globalValue = (v) => (v === "same_as_global" ? null : v);
    set("scanDepth", globalValue(strategy?.scan_depth), globalValue(was.scan_depth));
    const place = legacy ? entry : entry.position;
    const tag = legacy ? entry.position : place?.type;
    const atDepth = legacy && tag?.startsWith("at_depth_as_");
    const position = atDepth ? "at_depth" : tag;
    const role = atDepth ? tag.slice("at_depth_as_".length) : place?.role;
    if (positions.includes(position))
      set("position", positions.indexOf(position), Number(old.position ?? 0));
    if (roles.includes(role)) set("role", roles.indexOf(role), Number(old.role ?? 0));
    if (place?.depth != null) set("depth", place.depth, old.depth ?? 4);
    set("order", place?.order, old.order ?? 100);
    for (const k of ["sticky", "cooldown", "delay"])
      set(k, (legacy ? entry : entry.effect)?.[k], old[k] ?? null);
    if (legacy) {
      for (const [source, key] of Object.entries({
        display_index: "displayIndex",
        case_sensitive: "caseSensitive",
        match_whole_words: "matchWholeWords",
        use_group_scoring: "useGroupScoring",
        automation_id: "automationId",
        exclude_recursion: "excludeRecursion",
        prevent_recursion: "preventRecursion",
        delay_until_recursion: "delayUntilRecursion",
        group: "group",
        group_prioritized: "groupOverride",
        group_weight: "groupWeight",
      }))
        set(key, globalValue(entry[source]), globalValue(before[source]));
    } else {
      set("excludeRecursion", entry.recursion?.prevent_incoming, before.recursion.prevent_incoming);
      set("preventRecursion", entry.recursion?.prevent_outgoing, before.recursion.prevent_outgoing);
      set("delayUntilRecursion", entry.recursion?.delay_until, before.recursion.delay_until);
      set("extra", entry.extra, before.extra);
    }
    return result;
  }
  function findBook(name) {
    const book = session.books.find((b) => b.name === name);
    if (!book) throw Error("Worldbook not found: " + name);
    return book;
  }
  async function updateBook(name, fn, legacy = false) {
    const book = findBook(name);
    const previous = book.entries;
    const base = new Map(previous.map((row) => [row.uid, row]));
    const requested = await fn(previous.map((row) => bookEntry(row, legacy)));
    const next = requested.map((entry) => bookPatch(base.get(entry.uid) ?? {}, entry, legacy));
    const stored = await request("book", { id: book.id, previous, next });
    book.entries = Array.isArray(stored) ? stored : copy(next);
    return book.entries.map((row) => bookEntry(row, legacy));
  }
  async function addEntries(name, additions, legacy) {
    const final = await updateBook(name, (rows) => [...rows, ...additions], legacy);
    const added = final.slice(final.length - additions.length);
    return legacy
      ? { entries: final, new_uids: added.map((row) => row.uid) }
      : { worldbook: final, new_entries: added };
  }
  const helper = {
    ...eventAPI(null),
    ...variableAPI(null),
    getChatMessages,
    setChatMessages,
    deleteChatMessages,
    createChatMessages,
    getLastMessageId: () => ctx.chat.length - 1,
    setChatMessage: (message, id) => setChatMessages([{ message_id: id, message }]),
    // A redraw keeps the current edit. A previously delivered reply must
    // not overwrite a manual change by applying its original patch again.
    refreshOneMessage: async (id, owner = null) => {
      if (originFor(owner)?.mirrored) return;
      const row = selectMessage(id);
      const index = ctx.chat.indexOf(row);
      const event = row.is_user ? events.USER_MESSAGE_RENDERED : events.CHARACTER_MESSAGE_RENDERED;
      const current = row.ids[row.swipe_id];
      const edited =
        JSON.stringify(saved.state.messages[current]) !==
        JSON.stringify(session.state.messages[current]);
      if (!session.mirror && !edited) return emit(event, index);
      row.variables = copy(row.variables);
      try {
        await dispatchEventToScripts(event, [index], true);
      } finally {
        if (ctx.chat[index] === row) {
          row.variables = row.ids.map((key) => session.state.messages[key] ?? {});
        }
      }
      await flush();
    },
    getLoadedPresetName: () => session.name,
    getPreset,
    replacePreset,
    updatePresetWith: async (name, fn) => replacePreset(name, await fn(getPreset(name))),
    getTavernRegexes,
    replaceTavernRegexes,
    updateTavernRegexesWith: async (fn, o) =>
      replaceTavernRegexes(await fn(getTavernRegexes(o)), o),
    getScriptTrees: trees,
    replaceScriptTrees: replaceTrees,
    updateScriptTreesWith: async (fn, o) => replaceTrees(await fn(trees(o)), o),
    getAllEnabledScriptButtons: () =>
      Object.fromEntries([...frames.values()].map((f) => [f.script.key, buttons(f.script, true)])),
    getCurrentCharacterId: () => ctx.characterId,
    getCurrentCharacterName: () => ctx.name2,
    getWorldbookNames: () => session.books.map((b) => b.name),
    getCharWorldbookNames: () => ({
      primary: session.characterBooks?.[0] || null,
      additional: session.characterBooks?.slice(1) || [],
    }),
    getCurrentCharPrimaryLorebook: () => session.characterBooks?.[0] || null,
    getWorldbook: async (name) => findBook(name).entries.map((row) => bookEntry(row, false)),
    getLorebooks: () => session.books.map((b) => b.name),
    getLorebookEntries: async (name, { filter } = {}) => {
      const rows = findBook(name).entries.map((row) => bookEntry(row, true));
      return !filter || filter === "none"
        ? rows
        : rows.filter((row) =>
            Object.entries(filter).every(([k, v]) => JSON.stringify(row[k]) === JSON.stringify(v)),
          );
    },
    replaceWorldbook: async (name, entries) => {
      await updateBook(name, () => entries);
    },
    updateWorldbookWith: (name, fn) => updateBook(name, fn),
    createWorldbookEntries: (name, entries) => addEntries(name, entries, false),
    deleteWorldbookEntries: async (name, predicate) => {
      const deleted_entries = [];
      const worldbook = await updateBook(name, (rows) =>
        rows.filter((row) => {
          if (!predicate(row)) return true;
          deleted_entries.push(row);
          return false;
        }),
      );
      return { worldbook, deleted_entries };
    },
    replaceLorebookEntries: async (name, entries) => {
      await updateBook(name, () => entries, true);
    },
    updateLorebookEntriesWith: (name, fn) => updateBook(name, fn, true),
    setLorebookEntries: (name, entries) =>
      updateBook(
        name,
        (rows) => rows.map((row) => ({ ...row, ...entries.find((e) => e.uid === row.uid) })),
        true,
      ),
    createLorebookEntries: (name, entries) => addEntries(name, entries, true),
    deleteLorebookEntries: async (name, ids) => {
      let deleted = false;
      const entries = await updateBook(
        name,
        (rows) =>
          rows.filter((entry) => {
            if (!ids.includes(entry.uid)) return true;
            deleted = true;
            return false;
          }),
        true,
      );
      return { entries, delete_occurred: deleted };
    },
    injectPrompts: (items, options = {}) => {
      for (const item of items) injections.set(item.id, { ...item, once: options.once });
      return { uninject: () => items.forEach((item) => injections.delete(item.id)) };
    },
    uninjectPrompts: (ids) => ids.forEach((id) => injections.delete(id)),
    generate,
    generateRaw: (config) => generate(config, true),
    getModelList: (config) => request("models", config),
    ...stopsFor(null),
    triggerSlash,
    substitudeMacros: macros,
  };
  function settingsAPI(owner) {
    const writes = [
      "replacePreset",
      "updatePresetWith",
      "replaceTavernRegexes",
      "updateTavernRegexesWith",
      "replaceScriptTrees",
      "updateScriptTreesWith",
      "replaceWorldbook",
      "updateWorldbookWith",
      "createWorldbookEntries",
      "createLorebookEntries",
      "deleteWorldbookEntries",
      "replaceLorebookEntries",
      "updateLorebookEntriesWith",
      "setLorebookEntries",
      "deleteLorebookEntries",
    ];
    return Object.fromEntries(
      writes.map((name) => [
        name,
        (...args) => (originFor(owner)?.mirrored ? undefined : helper[name](...args)),
      ]),
    );
  }
  // Both IDs and names can contain slashes, including leading and trailing ones.
  const buttonEvent = (key, name) => JSON.stringify([key, name]);
  const buttonTargets = new Map();
  let scriptOrder = [];
  function buttons(s, eventNames = false) {
    if (s.button?.enabled === false || !Array.isArray(s.button?.buttons)) return [];
    return s.button.buttons
      .filter((b) => b?.name && b.visible !== false)
      .map((b) => {
        const event = buttonEvent(s.key || s.source + "/" + s.id, b.name);
        let target = buttonTargets.get(event);
        if (!eventNames && (target?.owner !== s || target.wire !== s.wire)) {
          target = {
            owner: s,
            wire: s.wire,
            name: b.name,
            id: "@button:" + ++sequence + ":" + event,
          };
          buttonTargets.set(event, target);
        }
        return {
          button_id: eventNames ? event : target.id,
          button_name: b.name,
          script_name: s.name,
          source: s.source,
          ...(frames.get(s.key)?.loadProblem &&
            !listeners.get(event)?.length && { unavailable: true }),
          ...(!eventNames && {
            origin_key: s.wire,
            identity: s.identity,
            location: s.location,
          }),
        };
      });
  }
  function notifyButtons() {
    const shown = scriptOrder.flatMap((key) =>
      frames.has(key) ? buttons(frames.get(key).script) : [],
    );
    const ids = new Set(shown.map((b) => b.button_id));
    for (const [event, target] of buttonTargets) {
      if (!ids.has(target.id)) buttonTargets.delete(event);
    }
    const pinOwners = new Map();
    for (const button of shown) {
      const slot = session.scriptKeys?.[button.origin_key];
      if (!slot) continue;
      const pin = buttonEvent(slot.replace(/\/+$/, ""), button.button_name);
      const previous = pinOwners.get(pin);
      if (previous) previous.unpinnable = button.unpinnable = true;
      pinOwners.set(pin, button);
    }
    post("buttons", shown);
    const status = {};
    for (const { script, loadProblem } of frames.values()) {
      const identity = script.identity;
      if (!identity) continue;
      const source =
        script.source === "character" ? "character:" + session.scriptCharacter : script.source;
      const names = buttons(script, true)
        .filter((button) => !button.unavailable)
        .map((button) => button.button_name);
      status[source + "/" + identity] = {
        hidden:
          !names.length &&
          Array.isArray(script.button?.buttons) &&
          script.button.buttons.length > 0,
        names,
        error: loadProblem?.error,
        uncertain: loadProblem?.uncertain,
        pending: !!loadProblem?.pendingKey,
      };
    }
    post("buttonStatus", status);
  }
  function resolveButton(input) {
    if (typeof input === "string") {
      if (!input.startsWith("@button:")) return input;
      const event = input.slice(input.indexOf(":", 8) + 1);
      const target = buttonTargets.get(event);
      return target?.id === input && !retired.has(target.owner) ? event : null;
    }
    // The browser can offer a button before its first iframe exists.
    const key = input.script_key,
      current = frames.get(scriptSlots.get(key));
    if (
      !current ||
      (input.duplicate && input.script_name !== (current.script.name ?? "")) ||
      (input.content !== undefined && current.script.content !== input.content) ||
      (input.version && input.version !== current.script.version) ||
      (input.identity && input.identity !== current.script.identity)
    )
      return null;
    return (
      buttons(current.script, true).find((b) => buttonEvent(key, b.button_name) === input.button_id)
        ?.button_id ?? null
    );
  }
  function api(owner) {
    const owned = eventAPI(owner);
    const local = Object.create(ctx);
    local.eventSource = {
      ...bus,
      on: owned.eventOn,
      once: owned.eventOnce,
      makeFirst: owned.eventMakeFirst,
      makeLast: owned.eventMakeLast,
      removeListener: owned.eventRemoveListener,
    };
    local.generate = (type, options) =>
      request(type === "continue" ? "continue" : "reply", options, originFor(owner));
    local.registerFunctionTool = (tool) => registerFunctionTool(tool, owner);
    local.unregisterFunctionTool = (name) => {
      if (tools.get(name)?.owner === owner) tools.delete(name);
    };
    const sil = Object.assign(Object.create(local), { getContext: () => local });
    const functions = {
      ...helper,
      ...settingsAPI(owner),
      ...stopsFor(owner),
      ...eventAPI(owner),
      ...variableAPI(owner),
      deleteChatMessages: (ids, options) => deleteChatMessages(ids, options, owner),
      setChatMessages: (changes, options) => setChatMessages(changes, options, owner),
      setChatMessage: (message, id) => setChatMessages([{ message_id: id, message }], {}, owner),
      refreshOneMessage: (id) => helper.refreshOneMessage(id, owner),
      generate: (config) => generate(config, false, owner),
      generateRaw: (config) => generate(config, true, owner),
      createChatMessages: (messages, options) =>
        createChatMessages(messages, options, originFor(owner)),
      triggerSlash: (command) => triggerSlash(command, originFor(owner)),
      getScriptId: () => owner.id,
      getScriptName: () => owner.name,
      getButtonEvent: (name) => buttonEvent(owner.key, name),
      getScriptButtons: () => copy(owner.button?.buttons || []),
      replaceScriptButtons: (next) => {
        owner.button = { enabled: true, buttons: copy(next) };
        notifyButtons();
      },
      getScriptWorldbookName: () => owner.book,
    };
    return { ...functions, TavernHelper: functions, SillyTavern: sil, toastr: window.toastr };
  }
  function list(trees, result = [], source) {
    for (const s of trees || []) {
      if (!s || s.enabled !== true) continue;
      if (s.type === "folder" && Array.isArray(s.scripts)) list(s.scripts, result, source);
      else if (s.type === "script" && typeof s.content === "string")
        result.push({ ...s, source, generatedId: !s.id, id: s.id || source + "-" + result.length });
    }
    return result;
  }
  async function runModule(w, code, scope) {
    const token = "__tavern_module_" + ++sequence;
    const bindings = new Set(Object.keys(scope ?? {}));
    let entered = false;
    if (scope)
      Object.defineProperty(w, token, {
        configurable: true,
        get() {
          entered = true;
          return scope;
        },
      });
    try {
      const evaluate = w.Function("url", "return import(url)");
      for (;;) {
        const prefix = scope ? "const {" + [...bindings].join(",") + "}=" + token + ";\n" : "";
        const url = w.URL.createObjectURL(new w.Blob([prefix, code], { type: "text/javascript" }));
        try {
          await evaluate(url);
          break;
        } catch (error) {
          // A local declaration takes precedence over an injected global. We
          // only retry a parse, never a module that has started executing.
          if (!scope || entered || error.name !== "SyntaxError") throw error;
          const clash = error.message.match(
            /Identifier '([\w$]+)' has already been declared|redeclaration of (?:const|let|var|function|import|class) ([\w$]+)/,
          );
          if (!clash || !bindings.delete(clash[1] || clash[2])) throw error;
        } finally {
          w.URL.revokeObjectURL(url);
        }
      }
    } finally {
      if (scope) delete w[token];
    }
  }
  async function load(script, key) {
    const frame = document.createElement("iframe");
    frame.hidden = true;
    frame.id = frame.name = "TH-script--" + script.name + "--" + script.id;
    document.body.appendChild(frame);
    let w = frame.contentWindow;
    let scope,
      realm = w;
    const globals = api(script);
    if (session.mirror) {
      // Sandboxed srcdoc has an opaque origin. Its nested windows cannot
      // share API objects, so give each module its own lexical scope here.
      const host = window;
      const events = new EventTarget();
      scope = {
        ...globals,
        parent: host,
        top: host,
        frameElement: frame,
        localStorage: storage(session.state.storage, script),
        setTimeout: host.setTimeout.bind(host),
        clearTimeout: host.clearTimeout.bind(host),
        addEventListener: events.addEventListener.bind(events),
        removeEventListener: events.removeEventListener.bind(events),
        dispatchEvent: events.dispatchEvent.bind(events),
      };
      followups(scope, script);
      // Extensions often obtain the API from the parent while keeping their
      // DOM and shared state there. Both API paths belong to this module.
      const parentWindow = new Proxy(host, {
        get(target, property) {
          if (
            property === "parent" ||
            property === "top" ||
            property === "self" ||
            property === "window"
          )
            return parentWindow;
          if (Object.hasOwn(globals, property)) return globals[property];
          if (["setTimeout", "clearTimeout", "localStorage"].includes(property))
            return scope[property];
          const value = Reflect.get(target, property, target);
          return typeof value === "function" && !value.prototype ? value.bind(target) : value;
        },
        set: (target, property, value) => Reflect.set(target, property, value, target),
      });
      scope.parent = scope.top = parentWindow;
      const proxy = new Proxy(scope, {
        get(target, property) {
          if (Reflect.has(target, property)) return Reflect.get(target, property);
          const value = host[property];
          return typeof value === "function" && !value.prototype ? value.bind(host) : value;
        },
      });
      scope.window = scope.self = scope.globalThis = proxy;
      scope.name = frame.name;
      realm = events;
      w = host;
    } else {
      Object.assign(w, globals);
      followups(w, script);
      Object.defineProperty(w, "localStorage", {
        value: storage(session.state.storage, script),
        configurable: true,
      });
      w.addEventListener("error", (e) => report(script, "script", e.error || e.message));
      w.addEventListener("unhandledrejection", (e) => report(script, "callback", e.reason));
    }
    frames.set(key, { script, frame, realm, declared: script.button, ticket: ++sequence });
    if (!Object.hasOwn(session.state.scripts, key))
      session.state.scripts[key] = copy(script.data || {});
    const code = script.content.replace(/^\s*\x60{3}[^\n]*\n([\s\S]*)\n\x60{3}\s*$/, "$1");
    try {
      initializing = key;
      prepareStartup(script);
      await runModule(w, code, scope);
    } catch (e) {
      report(script, "load", e);
    } finally {
      initializing = undefined;
    }
  }
  function unload(key, drain = false) {
    const { script, frame, realm, ticket } = frames.get(key);
    retired.add(script);
    if (problems.delete(key)) post("problemCleared", ticket);
    for (const handler of callbacks) {
      if (handler.owner !== script) continue;
      callbacks.delete(handler);
      handler.finish?.();
    }
    remove(script);
    const dispose = () => {
      realm.dispatchEvent(new Event("pagehide"));
      frame.remove();
    };
    const active = followupTasks.get(script);
    if (drain && active) active.dispose = dispose;
    else {
      followupTasks.delete(script);
      dispose();
    }
    for (const [name, tool] of tools) if (tool.owner === script) tools.delete(name);
    for (const [event, target] of buttonTargets)
      if (target.owner === script) {
        buttonTargets.delete(event);
        visiblePanels.delete(event);
      }
    frames.delete(key);
  }
  const scriptSlots = new Map();
  async function reconcile() {
    const current = new Map();
    scriptSlots.clear();
    for (const [source, items] of Object.entries(session.trees)) {
      const entries = list(items, [], source);
      const counts = new Map();
      if (!session.scriptKeys && !session.identities) {
        const count = (rows) => {
          for (const row of rows) {
            if (row?.type === "folder" && Array.isArray(row.scripts)) count(row.scripts);
            else if (row?.type === "script") counts.set(row.id, (counts.get(row.id) ?? 0) + 1);
          }
        };
        count(items);
      }
      for (const script of entries) {
        let wire = source + "/" + script.id;
        while (scriptSlots.has(wire)) wire += "/";
        const identity = session.identities?.[wire];
        let key = session.scriptKeys?.[wire] ?? (identity ? "@" + source + "/" + identity : wire);
        if (counts.get(script.id) > 1) key = JSON.stringify([source, script.id, script.name]);
        while (current.has(key)) key += "/";
        scriptSlots.set(wire, key);
        Object.assign(script, {
          key,
          wire,
          identity,
          family: source + "/" + (script.generatedId ? source + "-" : script.id),
          version: session.versions?.[wire],
          location: session.buttonLocations?.[wire],
        });
        current.set(key, script);
      }
    }
    scriptOrder = [...current.keys()];
    const versions = new Map();
    for (const script of current.values()) {
      const group = JSON.stringify([script.family, script.version]);
      const previous = versions.get(group);
      script.ambiguousVersion = !!previous;
      if (previous) previous.ambiguousVersion = true;
      versions.set(group, script);
    }
    for (const [key, old] of frames) {
      const script = current.get(key);
      if (
        !script ||
        script.content !== old.script.content ||
        (!session.scriptKeys && old.script.identity !== script.identity)
      ) {
        unload(key);
      } else {
        const declared = script.button;
        if (JSON.stringify(old.declared) === JSON.stringify(declared))
          script.button = old.script.button;
        old.declared = declared;
        Object.assign(old.script, script);
      }
    }
    for (const [key, s] of current) if (!frames.has(key)) await load(s, key);
    notifyButtons();
  }
  let surfaces;
  function hasSurface() {
    return [
      ...document.querySelectorAll(
        "body > :not(iframe,script,style,#chat,#send_form,#send_textarea,#extensionsMenu),html > div",
      ),
    ].some(
      (el) =>
        el.getClientRects().length &&
        el.getBoundingClientRect().height > 0 &&
        getComputedStyle(el).visibility !== "hidden",
    );
  }
  async function open(input) {
    session = input;
    if (fetchResource) window.fetch = scriptFetch;
    const state = (session.state ??= {});
    for (const key of [
      "messages",
      "scripts",
      "global",
      "character",
      "preset",
      "info",
      "extensions",
      "storage",
      "startup",
    ])
      state[key] ??= {};
    Object.defineProperty(window, "localStorage", {
      configurable: true,
      value: storage(state.storage),
    });
    window.toastr = Object.fromEntries(
      ["info", "error", "warning", "success"].map((level) => [
        level,
        (message, title) => post("notice", { level, message: String(message), title }),
      ]),
    );
    const characters = input.character ? [input.character] : [];
    ctx = {
      name1: input.user,
      name2: input.char,
      characterId: characters.length ? 0 : undefined,
      characters,
      chat: [],
      chatMetadata: { variables: input.variables || {} },
      powerUserSettings: {},
      extensionSettings: { variables: { global: state.global } },
      eventSource: bus,
      eventTypes: events,
      ToolManager: toolManager,
      registerFunctionTool,
      unregisterFunctionTool: (name) => tools.delete(name),
      getCurrentChatId: () => session.id,
      getChatId: () => session.id,
      substituteParams: macros,
      generate: (type, options) => request(type === "continue" ? "continue" : "reply", options),
      saveChatConditionalDebounced: dirty,
      saveSettingsDebounced: dirty,
      getTokenCountAsync: (text) => request("count", text),
      streamingProcessor: { isFinished: false, isStopped: false },
    };
    syncChat(input.chat);
    saved = copy(snapshot());
    savedPreset = presetView(session.preset);
    preset = copy(savedPreset);
    const publicAPI = { ...helper, ...settingsAPI(null) };
    Object.assign(window, publicAPI, {
      TavernHelper: publicAPI,
      SillyTavern: { ...ctx, getContext: () => ctx },
    });
    await reconcile();
    await emit(events.APP_READY);
    await emit(events.CHAT_CHANGED, session.id);
    loading = false;
    if (session.mirror) saved = copy(snapshot());
    else dirty();
    if (typeof MutationObserver !== "undefined") {
      document.addEventListener("click", followDialog, true);
      let visible = false;
      const update = () => {
        const next = hasSurface();
        if (visible === next) return;
        visible = next;
        post("surface", visible);
      };
      surfaces = new MutationObserver(update);
      surfaces.observe(document.body, { childList: true });
      update();
    }
    return [...problems.values()];
  }
  async function start(input) {
    await renewFollowups(generation);
    if (input.state || input.variables) {
      const persisted = copy(saved);
      await writing;
      await rebase({
        before: persisted,
        next: {
          state: { ...persisted.state, ...input.state },
          variables: input.variables ?? persisted.variables,
        },
      });
    }
    if (input.chat) syncChat(input.chat);
    await flush();
    session.model = input.model;
    session.canUseTools = input.canUseTools;
    generation = { type: input.type, token: input.token, omissions: {}, faults: [] };
    ctx.streamingProcessor.isFinished = false;
    ctx.streamingProcessor.isStopped = false;
    if (input.resuming) return;
    if (input.sent) await emit(events.MESSAGE_SENT, ctx.chat.length - 1);
    await emit(events.GENERATION_STARTED, input.type, {}, false);
    await emit(events.GENERATION_AFTER_COMMANDS, input.type, {}, false);
    if (input.activated?.length) await emit(events.WORLD_INFO_ACTIVATED, copy(input.activated));
  }
  async function prepare(input) {
    const current = generation;
    const original = input.tools.slice();
    const candidates = new Map();
    current.offered = new Map();
    current.faults = [];
    current.omissions = {};
    const data = { ...input, type: generation.type, model: session.model };
    await inject(data.messages);
    const ready = { chat: data.messages, dryRun: false };
    await emit(events.CHAT_COMPLETION_PROMPT_READY, ready);
    const generated = { prompt: ready.chat, type: generation.type };
    await emit(events.GENERATE_AFTER_DATA, generated, false);
    data.messages = generated.prompt;
    if (session.canUseTools) {
      for (const tool of tools.values()) {
        if (!original.some((t) => t.function.name === tool.name) && (await tool.shouldRegister())) {
          candidates.set(tool.name, tool);
          data.tools.push(tool.toFunctionOpenAI());
        }
      }
    }
    await emit(events.CHAT_COMPLETION_SETTINGS_READY, data);
    if (current !== generation) throw Error("Generation changed during script processing");
    if (!(await confirmRestoredText(current, data))) return { cancelled: true };
    const offered = [];
    for (const item of data.tools ?? []) {
      const name = item?.function?.name,
        tool = candidates.get(name);
      if (!tool || tools.get(name) !== tool || current.offered.has(name)) continue;
      const binding = String(++sequence);
      current.offered.set(name, { tool, binding });
      offered.push({ ...item.function, binding });
    }
    await flush();
    if (window.fetch !== scriptFetch) current.request = copy(data);
    return {
      messages: data.messages,
      tools: offered,
      choice: data.tool_choice,
      temperature: data.temperature,
      top_p: data.top_p,
      max_tokens: data.max_tokens,
    };
  }
  async function execute(input) {
    const offered = generation?.offered?.get(input.name);
    if (!offered || offered.binding !== input.binding || tools.get(input.name) !== offered.tool)
      throw Error("Script function is no longer active");
    const { tool } = offered;
    generation.publishing = true;
    generation.replyId = input.id;
    try {
      const result = await tool.action(input.args);
      const reply = ctx.chat.find((m) => m.ids.includes(input.id));
      await flush();
      return { result, text: reply?.mes };
    } finally {
      generation.publishing = false;
    }
  }
  async function finish(input) {
    const row = input.row;
    const i = ctx.chat.findIndex((m) => m.id === row.id || m.ids.includes(row.ids[row.swipe_id]));
    snapshot();
    const rows = ctx.chat.slice();
    rows[i < 0 ? rows.length : i] = row;
    syncChat(rows);
    const index = i < 0 ? rows.length - 1 : i;
    ctx.streamingProcessor.isFinished = input.stream;
    session.state.omissions = generation.omissions;
    const current = generation;
    current.finishing = true;
    current.publishing = true;
    try {
      await emit(events.MESSAGE_RECEIVED, index, current.type);
      await emit(events.CHARACTER_MESSAGE_RENDERED, index, current.type);
      await emit(events.GENERATION_ENDED, ctx.chat.length);
      await flush();
      return { text: ctx.chat[index].mes };
    } finally {
      current.publishing = false;
      current.finishing = false;
    }
  }
  async function stop() {
    const previous = generation;
    if (previous) previous.stopped = true;
    ctx.streamingProcessor.isStopped = true;
    await emit(events.GENERATION_STOPPED);
    if (previous === generation) generation = null;
    await renewFollowups(previous);
  }
  let activeMessage;
  function dismissMessage(ticket) {
    const item = activeMessage;
    if (!item || (ticket && ticket !== item.ticket)) return;
    activeMessage = undefined;
    retired.add(item.owner);
    remove(item.owner);
    for (const [key, tool] of tools) if (tool.owner === item.owner) tools.delete(key);
    item.dispose();
    item.element.remove();
  }
  function checkMessage() {
    const current = activeMessage;
    if (current && !ctx.chat.some((row) => row.ids[row.swipe_id] === current.id)) {
      dismissMessage();
      post("messageClosed", current.ticket);
    }
  }
  async function displayMessage({ id, slot, html, ticket }) {
    if (session.mirror) await followHistory();
    const find = () => ctx.chat.findIndex((row) => row.ids[row.swipe_id] === id);
    const index = find();
    if (index < 0) throw Error("The displayed reply changed");
    dismissMessage();
    const name = "TH-message--" + index + "--" + slot;
    const owner = {
      name,
      id,
      key: "message/" + id + "/" + slot,
      source: "message",
      messageIndex: find,
    };
    const host = document.createElement("section");
    host.id = name + "-surface";
    host.style.cssText =
      "position:fixed;inset:0;overflow:auto;z-index:2147483647;background:Canvas;color:CanvasText;color-scheme:light dark";
    document.body.append(host);
    const item = (activeMessage = { id, ticket, owner, element: host, dispose: () => {} });
    const globals = api(owner);
    const currentId = () => {
      const i = find();
      if (i < 0 || item !== activeMessage) throw Error("The displayed reply changed");
      return i;
    };
    const methods = {
      getCurrentMessageId: currentId,
      getIframeName: () => name,
      getMessageId: () => currentId(),
    };
    Object.assign(globals.TavernHelper, methods);
    Object.assign(globals, methods);
    try {
      await emit(iframeEvents.MESSAGE_IFRAME_RENDER_STARTED, name);
      if (item !== activeMessage) return false;
      if (!session.mirror) {
        const frame = document.createElement("iframe");
        frame.id = frame.name = name;
        frame.style.cssText = "display:block;width:100%;height:100%;border:0";
        host.append(frame);
        const w = frame.contentWindow,
          d = w.document;
        d.open();
        Object.assign(w, globals);
        Object.defineProperty(w, "localStorage", {
          value: storage(session.state.storage, owner),
          configurable: true,
        });
        await new Promise((resolve, reject) => {
          item.dispose = () => {
            w.dispatchEvent(new w.Event("pagehide"));
            resolve();
          };
          w.addEventListener("error", (e) => reject(e.error || Error(e.message)), { once: true });
          w.addEventListener("load", resolve, { once: true });
          d.write(
            '<meta name="viewport" content="width=device-width, initial-scale=1"><style>:root{color-scheme:light dark}</style>' +
              html,
          );
          d.close();
        });
      } else {
        // Nested opaque frames cannot synchronously reach the shared parent.
        // Keep the markup in this sandbox with its own styles and selectors.
        const root = host.attachShadow({ mode: "open" });
        const parsed = new DOMParser().parseFromString(html, "text/html");
        const tags = [...parsed.querySelectorAll("script")];
        for (const tag of tags) tag.remove();
        const body = document.createElement("div");
        for (const attr of parsed.body.attributes) body.setAttribute(attr.name, attr.value);
        body.append(...parsed.body.childNodes);
        root.append(...parsed.head.querySelectorAll("style,link"), body);
        const doc = new Proxy(root, {
          get(target, key) {
            if (key === "body" || key === "documentElement") return body;
            if (key === "head") return root;
            if (key === "defaultView") return child;
            const base = key in target ? target : document;
            const value = base[key];
            return typeof value === "function" ? value.bind(base) : value;
          },
        });
        const lifetime = new EventTarget(),
          timers = new Set();
        const scope = {
          ...globals,
          document: doc,
          parent: window,
          top: window,
          name,
          frameElement: host,
          localStorage: storage(session.state.storage, owner),
          addEventListener: lifetime.addEventListener.bind(lifetime),
          removeEventListener: lifetime.removeEventListener.bind(lifetime),
          dispatchEvent: lifetime.dispatchEvent.bind(lifetime),
          setTimeout: (fn, delay, ...args) => {
            const handle = setTimeout(() => {
              timers.delete(handle);
              fn(...args);
            }, delay);
            timers.add(handle);
            return handle;
          },
          setInterval: (fn, delay, ...args) => {
            const handle = setInterval(fn, delay, ...args);
            timers.add(handle);
            return handle;
          },
        };
        const child = new Proxy(scope, {
          get(target, key) {
            if (key in target) return target[key];
            const v = window[key];
            return typeof v === "function" && !v.prototype ? v.bind(window) : v;
          },
        });
        scope.window = scope.self = scope.globalThis = child;
        item.dispose = () => {
          lifetime.dispatchEvent(new Event("pagehide"));
          for (const h of timers) clearTimeout(h);
        };
        const handlers = [];
        for (const node of [body, ...body.querySelectorAll("*")])
          for (const attr of [...node.attributes]) {
            if (!/^on[a-z]+$/i.test(attr.name)) continue;
            node.removeAttribute(attr.name);
            handlers.push({ node, key: attr.name, handler: attr.value });
          }
        const declarations = "const {" + Object.keys(scope).join(",") + "}=__scope;\n";
        const code = tags
          .filter((tag) => !tag.src && (!tag.type || /javascript/.test(tag.type)))
          .map((tag) => tag.textContent)
          .join("\n;\n");
        const wire = handlers
          .map(
            ({ key, handler }, i) =>
              "__handlers[" + i + "].node." + key + "=function(event){" + handler + "\n};",
          )
          .join("\n");
        for (const tag of tags) {
          if (tag.src) await Function("url", "return import(url)")(tag.src);
          else if (tag.type === "module") await runModule(window, tag.textContent, scope);
        }
        if (item !== activeMessage) return false;
        const run = Function(
          "__scope",
          "__handlers",
          declarations + "return function(){\n" + code + "\n;" + wire + "\n}",
        );
        run(scope, handlers).call(child);
        root.dispatchEvent(new Event("DOMContentLoaded"));
        lifetime.dispatchEvent(new Event("load"));
      }
      if (item !== activeMessage) return false;
      await emit(iframeEvents.MESSAGE_IFRAME_RENDER_ENDED, name);
      return true;
    } catch (e) {
      dismissMessage(ticket);
      throw e;
    }
  }
  let readingHistory;
  let historyChanged = false;
  function followHistory() {
    if (!session?.mirror || loading) return;
    const panelId = session.id;
    historyChanged = true;
    if (readingHistory) return readingHistory;
    readingHistory = (async () => {
      while (historyChanged) {
        historyChanged = false;
        await writing;
        const before = saved;
        const { chat, state, variables, scripts } = await invoke("history", {});
        if (session.id !== panelId) return;
        await writing;
        const prior = new Map(
          ctx.chat.map((m) => [
            m.id,
            { id: m.ids[m.swipe_id], text: m.mes, index: m.swipe_id, ids: m.ids },
          ]),
        );
        await rebase({ before, next: { state, variables } });
        if (scripts) {
          Object.assign(session, scripts);
          await reconcile();
        }
        syncChat(chat);
        for (const [index, row] of ctx.chat.entries()) {
          const old = prior.get(row.id);
          if (!old) continue;
          const event =
            row.edited_from && !old.ids.includes(row.ids[row.swipe_id])
              ? events.MESSAGE_EDITED
              : old.index !== row.swipe_id || old.id !== row.ids[row.swipe_id]
                ? events.MESSAGE_SWIPED
                : old.text !== row.mes
                  ? events.MESSAGE_EDITED
                  : null;
          if (event) await dispatchEventToScripts(event, [index], true);
        }
      }
    })().finally(() => {
      readingHistory = undefined;
    });
    return readingHistory;
  }
  const visiblePanels = new Map();
  const dialogSelector = 'dialog[open],[role="dialog"],[aria-modal="true"]';
  const visibleDialogs = () =>
    [...document.querySelectorAll(dialogSelector)].filter(
      (element) =>
        element.getClientRects().length && getComputedStyle(element).visibility !== "hidden",
    );
  // Only a transition started inside this panel can hand its button over to a child.
  function followDialog(event) {
    for (const [id, panels] of visiblePanels) {
      if (!panels.some((element) => element.contains(event.target))) continue;
      const before = new Set(visibleDialogs());
      requestAnimationFrame(() => {
        if (visiblePanels.get(id) !== panels) return;
        for (const child of visibleDialogs()) {
          if (!before.has(child) && !panels.includes(child)) panels.push(child);
        }
      });
      break;
    }
  }
  const commands = {
    open,
    start,
    prepare,
    availableTools: async (specs) => {
      const available = [];
      for (const spec of specs) {
        const current = generation?.offered?.get(spec.name);
        if (
          current?.binding === spec.binding &&
          current.tool === tools.get(spec.name) &&
          (await current.tool.shouldRegister())
        )
          available.push(spec);
      }
      return available;
    },
    execute,
    finish,
    stop,
    snapshot,
    rebase,
    response: reportResponse,
    leave: async (token) => {
      if (token && token !== generation?.token) return;
      if (generation) generation.left = true;
      await renewFollowups(generation);
    },
    presetChanged: async (views) => {
      savedPreset = presetView(views.saved);
      preset = presetView(views.current);
      session.preset = views.current;
      await emit(events.SETTINGS_UPDATED);
    },
    generationProgress,
    history: followHistory,
    displayMessage,
    dismissMessage,
    mirror: async () => {
      try {
        await flush();
      } catch (e) {
        report(null, "save", e);
      }
      return Object.fromEntries(initialization);
    },
    surface: () => ({ visible: hasSurface() }),
    flush,
    event: async ({ name, args }) => emit(name, ...args),
    button: async (input) => {
      const pressed =
        typeof input === "string" ? buttonTargets.get(resolveButton(input)) : undefined;
      if (session.mirror && !rendering.size) await followHistory();
      let id = resolveButton(input);
      // Renaming a unique script preserves its source identity and code. A
      // duplicate, a move to a different slot or new code must not inherit the tap.
      if (id === null && pressed?.owner.identity && pressed.owner.version) {
        const { wire, owner, name } = pressed;
        const current = frames.get(scriptSlots.get(wire))?.script;
        if (
          current &&
          current.name !== owner.name &&
          current.id === owner.id &&
          current.source === owner.source &&
          current.location === owner.location
        ) {
          id = resolveButton({
            script_key: wire,
            button_id: buttonEvent(wire, name),
            identity: owner.identity,
            version: owner.version,
          });
        }
      }
      if (id === null) return { changed: true };
      const target = buttonTargets.get(id);
      const failure = target && frames.get(target.owner.key)?.loadProblem;
      if (failure && !listeners.get(id)?.length) {
        post("problem", failure);
        return { unavailable: true };
      }
      if (session.mirror) {
        const script = listeners.get(id)?.[0]?.owner;
        if (script && (rendering.has(script) || followupTasks.get(script)?.turn === mirrored)) {
          // A suspended mirror callback retains the display-only API. A new
          // explicit action gets an independent instance of just this script.
          unload(script.key, true);
          await load({ ...script }, script.key);
          if (frames.get(script.key)?.script?.content !== script.content) return { changed: true };
          notifyButtons();
        }
      }
      const opened = () =>
        new Set(
          [
            ...document.querySelectorAll(
              'body *:not(script):not(style),html>div,html>div :is(dialog[open],[role="dialog"],[aria-modal="true"])',
            ),
          ].filter(
            (el) =>
              el.getClientRects().length &&
              getComputedStyle(el).visibility !== "hidden" &&
              getComputedStyle(el).opacity !== "0",
          ),
        );
      const before = opened();
      if (visiblePanels.get(id)?.some((el) => before.has(el))) return { visible: true };
      await emit(id);
      await new Promise((resolve) => setTimeout(resolve, 40));
      const panels = [...opened()].filter(
        (el) => !before.has(el) && el.getBoundingClientRect().height > 10,
      );
      if (panels.length) visiblePanels.set(id, panels);
      else visiblePanels.delete(id);
      return { visible: panels.length > 0 };
    },
    restart: async ({ id, version, pendingKey, attempt }) => {
      const entry = frames.get(id);
      if (!entry || entry.script.version !== version) return { changed: true };
      const receipt = session.state.startup[id];
      const previous = receipt.actions[pendingKey];
      if (receipt.uncertain || (previous?.pending && (previous.attempt ?? 0) === attempt)) {
        if (previous?.pending) {
          const history = (receipt.interrupted ??= {});
          (history[pendingKey] ??= []).push(previous);
          delete receipt.actions[pendingKey];
          initialization.delete(pendingKey);
        }
        delete receipt.uncertain;
        unload(id);
        await load({ ...entry.script, button: entry.declared }, id);
        await flush();
        notifyButtons();
      }
      return { actions: receipt.actions };
    },
    retry: async ({ id, ticket, restart }) => {
      const entry = frames.get(id);
      const issue = problems.get(id);
      if (!entry || entry.ticket !== ticket || !issue || entry.retrying) return { changed: true };
      if (issue.uncertain) {
        if (!restart) return { changed: true };
        const selection = {
          id,
          version: entry.script.version,
          pendingKey: issue.pendingKey,
          attempt: issue.attempt,
        };
        if (!session.mirror) return commands.restart(selection);
        entry.retrying = true;
        let outcome;
        try {
          outcome = await invoke("restart", selection);
        } finally {
          entry.retrying = false;
        }
        if (frames.get(id) !== entry || !outcome?.actions) return { changed: true };
        const receipt = session.state.startup[id];
        delete receipt.uncertain;
        receipt.actions = copy(outcome.actions);
        Object.assign(session.mirror, outcome.actions);
        saved.state.startup[id] = copy(receipt);
        await followHistory();
        if (frames.get(id) !== entry) return { changed: true };
      }
      unload(id);
      await load({ ...entry.script, button: entry.declared }, id);
      notifyButtons();
    },
    stream: async (text) => emit(events.STREAM_TOKEN_RECEIVED, text),
    change: async ({ chat, name, index }) => {
      snapshot();
      syncChat(chat);
      if (name) await emit(name, index);
      dirty();
    },
    reload: async (input) => {
      if (input.mirror) session.mirror = input.mirror;
      session.scriptKeys = input.scriptKeys;
      session.versions = input.versions;
      session.identities = input.identities;
      session.scriptCharacter = input.scriptCharacter;
      session.buttonLocations = input.buttonLocations;
      session.trees = input.trees;
      session.preset = input.preset;
      savedPreset = presetView(input.preset);
      preset = copy(savedPreset);
      await reconcile();
      await emit(events.SETTINGS_UPDATED);
    },
    close: async () => {
      dismissMessage();
      if (surfaces) document.removeEventListener("click", followDialog, true);
      surfaces?.disconnect();
      visiblePanels.clear();
      buttonTargets.clear();
      for (const handler of callbacks) handler.finish?.();
      callbacks.clear();
      if (generation) generation.stopped = true;
      await flush();
      for (const key of [...frames.keys()]) unload(key);
      for (const task of followupTasks.values()) task.dispose?.();
      followupTasks.clear();
      clearTimeout(dirtyTimer);
    },
  };
  window.RikkiTavern = {
    async call(id, method, args) {
      try {
        const data = await commands[method](args);
        post("result", { id, data });
      } catch (e) {
        post("result", { id, error: String(e.message || e) });
      }
    },
    async reply({ id, data, error, cancelled, receipt, variables }) {
      const job = pending.get(id);
      if (!job) return;
      pending.delete(id);
      if (receipt && variables && job.before) {
        // Apply only fields which have not been changed locally since dispatch.
        // Keep pending writes distinct from the baseline used by flush().
        const current = ctx.chatMetadata.variables;
        const remote = mergeEdit(job.before, variables, saved.variables, []);
        const latest = mergeEdit(saved.variables, remote, current, []);
        saved = { ...saved, variables: copy(mergeEdit(current, latest, saved.variables, [])) };
        ctx.chatMetadata.variables = copy(latest);
      }
      if (cancelled) job.reject(cancelledRequest());
      else if (error) job.reject(Error(error));
      else job.resolve(data);
      if (receipt && variables) {
        // A button handler may await other APIs before it updates variables.
        // A detached promise has no enclosing listener to join.
        if (job.handler?.done) await job.handler.done;
        else await new Promise((resolve) => setTimeout(resolve, 0));
        await flush().catch((e) => report(null, "save", e));
      }
      if (receipt) post("received", receipt);
    },
  };
})();
