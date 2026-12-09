/*
 * Browser-side log of LLM communication.
 *
 * Every chat request and its streamed response is stored in IndexedDB so the user can
 * inspect what was actually sent to and received from the model. The store is capped at
 * MAX_BYTES (50 MB); when it grows beyond that the oldest entries are evicted first.
 *
 * Nothing here talks to the server: the log lives only in this browser profile.
 */
(function (global) {
  'use strict';

  const DB_NAME = 'llm-log';
  const DB_VERSION = 1;
  const STORE = 'entries';
  const MAX_BYTES = 50 * 1024 * 1024;

  let dbPromise = null;
  /** Cached byte total of the store; null until the first scan. */
  let cachedBytes = null;

  function open() {
    if (dbPromise) return dbPromise;
    dbPromise = new Promise((resolve, reject) => {
      if (!global.indexedDB) {
        reject(new Error('IndexedDB is not available in this browser.'));
        return;
      }
      const request = global.indexedDB.open(DB_NAME, DB_VERSION);
      request.onupgradeneeded = () => {
        const db = request.result;
        if (!db.objectStoreNames.contains(STORE)) {
          const store = db.createObjectStore(STORE, { keyPath: 'id', autoIncrement: true });
          store.createIndex('ts', 'ts');
        }
      };
      request.onsuccess = () => resolve(request.result);
      request.onerror = () => reject(request.error || new Error('Could not open IndexedDB.'));
      request.onblocked = () => reject(new Error('IndexedDB is blocked by another tab.'));
    });
    return dbPromise;
  }

  /** Size of an entry in bytes, measured on its JSON representation. */
  function byteSize(value) {
    const json = JSON.stringify(value);
    if (global.TextEncoder) {
      return new global.TextEncoder().encode(json).length;
    }
    return json.length * 2;
  }

  /**
   * IndexedDB cannot structured-clone Proxy objects, and Alpine.js wraps reactive state
   * in proxies. A JSON round-trip turns the entry into plain data (and drops functions).
   */
  function plain(value) {
    return JSON.parse(JSON.stringify(value));
  }

  function requestResult(request) {
    return new Promise((resolve, reject) => {
      request.onsuccess = () => resolve(request.result);
      request.onerror = () => reject(request.error);
    });
  }

  /** Adds one entry (without id) and returns the generated id. */
  async function add(entry) {
    const db = await open();
    const data = plain(entry);
    const record = Object.assign({}, data, { size: byteSize(data) });
    const id = await new Promise((resolve, reject) => {
      const tx = db.transaction(STORE, 'readwrite');
      const request = tx.objectStore(STORE).add(record);
      request.onsuccess = () => resolve(request.result);
      request.onerror = () => reject(request.error);
      tx.onabort = () => reject(tx.error || new Error('IndexedDB transaction aborted.'));
    });
    if (cachedBytes !== null) cachedBytes += record.size;
    await enforceLimit();
    return id;
  }

  /** Total bytes and entry count currently stored. */
  async function usage() {
    const db = await open();
    return new Promise((resolve, reject) => {
      const tx = db.transaction(STORE, 'readonly');
      const cursorRequest = tx.objectStore(STORE).openCursor();
      let bytes = 0;
      let count = 0;
      cursorRequest.onsuccess = () => {
        const cursor = cursorRequest.result;
        if (!cursor) {
          cachedBytes = bytes;
          resolve({ bytes, count, maxBytes: MAX_BYTES });
          return;
        }
        bytes += cursor.value.size || 0;
        count += 1;
        cursor.continue();
      };
      cursorRequest.onerror = () => reject(cursorRequest.error);
    });
  }

  /** Deletes the oldest entries until the store is at or below {@code targetBytes}. */
  async function evictOldest(targetBytes) {
    const db = await open();
    const current = await usage();
    if (current.bytes <= targetBytes) return;
    let bytes = current.bytes;
    await new Promise((resolve, reject) => {
      const tx = db.transaction(STORE, 'readwrite');
      const index = tx.objectStore(STORE).index('ts');
      const cursorRequest = index.openCursor();
      let done = false;
      cursorRequest.onsuccess = () => {
        const cursor = cursorRequest.result;
        if (done || !cursor) {
          done = true;
          resolve();
          return;
        }
        if (bytes <= targetBytes) {
          done = true;
          resolve();
          return;
        }
        bytes -= cursor.value.size || 0;
        cursor.delete();
        cursor.continue();
      };
      cursorRequest.onerror = () => reject(cursorRequest.error);
    });
    cachedBytes = bytes;
  }

  /** Evicts only when the cached total says the cap was exceeded. */
  async function enforceLimit() {
    if (cachedBytes === null) {
      await usage();
    }
    if (cachedBytes !== null && cachedBytes > MAX_BYTES) {
      await evictOldest(MAX_BYTES);
    }
  }

  /**
   * Stores an entry, evicting old data when the browser reports a quota problem.
   * Never throws for quota errors — logging must not break the chat.
   */
  async function record(entry) {
    try {
      return await add(entry);
    } catch (e) {
      if (e && (e.name === 'QuotaExceededError' || e.code === 22)) {
        await evictOldest(Math.floor(MAX_BYTES / 2));
        return add(entry);
      }
      throw e;
    }
  }

  /** Newest entries first. {@code beforeTs} pages backwards through the log. */
  async function list(options) {
    const opts = options || {};
    const limit = opts.limit || 100;
    const db = await open();
    return new Promise((resolve, reject) => {
      const tx = db.transaction(STORE, 'readonly');
      const index = tx.objectStore(STORE).index('ts');
      const range = opts.beforeTs ? IDBKeyRange.upperBound(opts.beforeTs, true) : null;
      const cursorRequest = index.openCursor(range, 'prev');
      const out = [];
      cursorRequest.onsuccess = () => {
        const cursor = cursorRequest.result;
        if (!cursor || out.length >= limit) {
          resolve(out);
          return;
        }
        out.push(cursor.value);
        cursor.continue();
      };
      cursorRequest.onerror = () => reject(cursorRequest.error);
    });
  }

  async function get(id) {
    const db = await open();
    const tx = db.transaction(STORE, 'readonly');
    return requestResult(tx.objectStore(STORE).get(id));
  }

  async function remove(id) {
    const db = await open();
    const existing = await get(id);
    await new Promise((resolve, reject) => {
      const tx = db.transaction(STORE, 'readwrite');
      tx.objectStore(STORE).delete(id);
      tx.oncomplete = () => resolve();
      tx.onerror = () => reject(tx.error);
    });
    if (cachedBytes !== null && existing) cachedBytes -= existing.size || 0;
  }

  async function clear() {
    const db = await open();
    await new Promise((resolve, reject) => {
      const tx = db.transaction(STORE, 'readwrite');
      tx.objectStore(STORE).clear();
      tx.oncomplete = () => resolve();
      tx.onerror = () => reject(tx.error);
    });
    cachedBytes = 0;
  }

  global.LlmLog = {
    MAX_BYTES,
    record,
    add,
    list,
    get,
    remove,
    clear,
    usage,
    byteSize
  };
})(window);
