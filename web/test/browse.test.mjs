import { test } from "node:test";
import assert from "node:assert/strict";
import { build } from "esbuild";

// Browse and search (docs/WEB_LIBRARY_PROTOCOL.md, "Browse and search"): the pure helpers and the fake phone.
async function load(entry) {
  const bundled = await build({ entryPoints: [entry], bundle: true, format: "esm", write: false, platform: "neutral" });
  return import(`data:text/javascript;base64,${Buffer.from(bundled.outputFiles[0].text).toString("base64")}`);
}
const p = await load("src/weblibrary/protocol.ts");
const b = await load("src/weblibrary/browse.ts");
const { FakePhone } = await load("src/weblibrary/fake-phone.ts");
const logic = await load("src/logic.ts");
const settle = () => new Promise((resolve) => setImmediate(resolve));

/** A protocol client connected to a fake phone, after `hello`. */
async function connected(options = {}) {
  let client;
  const phone = new FakePhone((text) => client.receive(text), (frame) => client.receive(frame.slice().buffer), options);
  client = new p.ProtocolClient((text) => phone.handle(text));
  const hello = await client.request("hello", { protocol: 1, client: "web" });
  return { client, phone, hello };
}

// Every filter type of the contract, with a group holding each child type.
const FILTERS = [
  { type: "header", name: "Note" },
  { type: "separator" },
  { type: "text", name: "Author", state: "" },
  { type: "checkbox", name: "Completed only", state: false },
  { type: "tristate", name: "Colored", state: 0 },
  { type: "select", name: "Type", values: ["Any", "Manga", "Manhwa"], state: 0 },
  { type: "sort", name: "Sort", values: ["Popular", "Latest", "Title"], state: { index: 0, ascending: false } },
  { type: "sort", name: "Order", values: ["A", "B"], state: null },
  { type: "group", name: "Genres", filters: [
    { type: "tristate", name: "Action", state: 0 },
    { type: "tristate", name: "Romance", state: 2 },
    { type: "checkbox", name: "Oneshot", state: true },
    { type: "text", name: "Tag", state: "x" },
    { type: "select", name: "Year", values: ["Any", "2024"], state: 1 },
    { type: "sort", name: "Inner", values: ["P", "Q"], state: { index: 1, ascending: true } },
  ] },
];

// ---------- features gate ----------

test("Browse needs a phone whose hello lists the browse feature", () => {
  assert.equal(b.supportsBrowse({ protocol: 1, deviceName: "x", appBuild: 1, librarySize: 0, features: ["browse"] }), true);
  assert.equal(b.supportsBrowse({ protocol: 1, deviceName: "x", appBuild: 1, librarySize: 0, features: ["other", "browse"] }), true);
  assert.equal(b.supportsBrowse({ protocol: 1, deviceName: "x", appBuild: 1, librarySize: 0 }), false);
  assert.equal(b.supportsBrowse({ protocol: 1, deviceName: "x", appBuild: 1, librarySize: 0, features: "browse" }), false);
  assert.equal(b.supportsBrowse({ protocol: 1, deviceName: "x", appBuild: 1, librarySize: 0, features: [] }), false);
  assert.equal(b.supportsBrowse(null), false);
  assert.equal(b.BROWSE_UNSUPPORTED, "Update Mihon Together on your phone to search your sources.");
});

test("the fake phone says browse in hello, unless told it's an older phone", async () => {
  assert.deepEqual((await connected()).hello.features, ["browse"]);
  const old = await connected({ features: [] });
  assert.equal(b.supportsBrowse(old.hello), false);
  await assert.rejects(old.client.request("sources.list"), (e) => e.code === "bad_request");
});

// ---------- routes ----------

test("routes: browse and one source come before the title route", () => {
  assert.deepEqual(p.parseLibraryRoute("/my-library/browse"), { view: "browse" });
  assert.deepEqual(p.parseLibraryRoute("/my-library/browse/"), { view: "browse" });
  assert.deepEqual(p.parseLibraryRoute("/my-library/browse/2499283573021220255"), { view: "source", sourceId: "2499283573021220255" });
  assert.deepEqual(p.parseLibraryRoute("/my-library/123"), { view: "manga", mangaId: "123" });
  assert.deepEqual(p.parseLibraryRoute("/my-library/123/9876"), { view: "reader", mangaId: "123", chapterId: "9876" });
  assert.equal(p.parseLibraryRoute("/my-library/browse/1/2"), null);
  // The site's router already sends these paths to My library.
  for (const path of ["/my-library/browse", "/my-library/browse/2499283573021220255"]) assert.ok(logic.knownRoute(path), path);
});

// ---------- filters ----------

test("filters from the phone are checked: every type passes, anything else is refused", () => {
  assert.deepEqual(b.parseFilters({ filters: FILTERS }), FILTERS);
  assert.deepEqual(b.parseFilters({ filters: [] }), []);
  assert.throws(() => b.parseFilters({ filters: [{ type: "slider", name: "x" }] }));
  assert.throws(() => b.parseFilters({ filters: [{ type: "group", name: "g", filters: [{ type: "group", name: "inner", filters: [] }] }] }));
  assert.throws(() => b.parseFilters({ filters: [{ type: "select", name: "s", values: "a", state: 0 }] }));
  assert.throws(() => b.parseFilters({}));
});

test("filter state starts at the source's defaults: one entry per filter, groups nested, null for header and separator", () => {
  const state = b.defaultFilterState(FILTERS);
  assert.deepEqual(state, [null, null, "", false, 0, 0, { index: 0, ascending: false }, null,
    [0, 2, true, "x", 1, { index: 1, ascending: true }]]);
  // A copy: changing it doesn't touch the filters.
  state[8][0] = 1;
  assert.equal(FILTERS[8].filters[0].state, 0);
});

test("unchanged filters are sent as null (the source's defaults); changed ones as the full state array", () => {
  const state = b.defaultFilterState(FILTERS);
  assert.equal(b.filterPayload(FILTERS, state), null);
  assert.equal(b.filterPayload([], []), null);
  let changed = b.setFilter(state, [2], "Oda");
  changed = b.setFilter(changed, [3], true);
  changed = b.setFilter(changed, [4], b.nextTristate(0));
  changed = b.setFilter(changed, [5], 2);
  changed = b.setFilter(changed, [6], b.sortClick({ index: 0, ascending: false }, 0));
  changed = b.setFilter(changed, [7], b.sortClick(null, 1));
  changed = b.setFilter(changed, [8, 0], 1);
  changed = b.setFilter(changed, [8, 1], b.nextTristate(2));
  // The original state is left alone (immutable updates).
  assert.deepEqual(state, b.defaultFilterState(FILTERS));
  assert.deepEqual(b.filterPayload(FILTERS, changed), [null, null, "Oda", true, 1, 2, { index: 0, ascending: true }, { index: 1, ascending: true },
    [1, 0, true, "x", 1, { index: 1, ascending: true }]]);
  assert.equal(b.activeFilterCount(FILTERS, changed), 8);
  assert.equal(b.activeFilterCount(FILTERS, state), 0);
  // Reset is the defaults again.
  assert.equal(b.filterPayload(FILTERS, b.defaultFilterState(FILTERS)), null);
});

test("tristate cycles ignore, include, exclude; sort flips the direction of the chosen entry, a new entry keeps the direction (like the app)", () => {
  assert.deepEqual([0, 1, 2].map(b.nextTristate), [1, 2, 0]);
  assert.deepEqual(b.sortClick({ index: 2, ascending: true }, 2), { index: 2, ascending: false });
  assert.deepEqual(b.sortClick({ index: 2, ascending: false }, 2), { index: 2, ascending: true });
  assert.deepEqual(b.sortClick({ index: 2, ascending: true }, 0), { index: 0, ascending: true });
  assert.deepEqual(b.sortClick({ index: 2, ascending: false }, 0), { index: 0, ascending: false });
  assert.deepEqual(b.sortClick(null, 1), { index: 1, ascending: true });
});

test("the fake phone applies filters by position and refuses a wrong length or type", async () => {
  const { client } = await connected();
  const { sources } = await client.request("sources.list");
  const source = sources.find((s) => s.name === "Demo Comics");
  const filters = b.parseFilters(await client.request("source.filters", { sourceId: source.sourceId }));
  assert.deepEqual(new Set(filters.flatMap((f) => [f.type, ...(f.filters ?? []).map((c) => c.type)])),
    new Set(["header", "separator", "text", "checkbox", "tristate", "select", "sort", "group"]));
  const state = b.defaultFilterState(filters);
  const page = await client.request("source.browse", { sourceId: source.sourceId, mode: "search", query: "", page: 1, filters: state });
  assert.ok(page.items.length > 0);
  await assert.rejects(client.request("source.browse", { sourceId: source.sourceId, mode: "search", query: "", page: 1, filters: state.slice(1) }),
    (e) => e.code === "bad_request");
  const wrong = [...state];
  wrong[filters.findIndex((f) => f.type === "checkbox")] = "yes";
  await assert.rejects(client.request("source.browse", { sourceId: source.sourceId, mode: "search", query: "", page: 1, filters: wrong }),
    (e) => e.code === "bad_request");
  // The checkbox "Completed only" narrows the results.
  const only = b.setFilter(state, [filters.findIndex((f) => f.type === "checkbox")], true);
  const narrowed = await client.request("source.browse", { sourceId: source.sourceId, mode: "search", query: "", page: 1, filters: only });
  assert.ok(narrowed.items.length < page.items.length || !narrowed.hasNextPage);
  const none = await client.request("source.filters", { sourceId: sources.find((s) => s.name === "Plain Source").sourceId });
  assert.deepEqual(none, { filters: [] });
});

// ---------- paging ----------

test("paging asks page 1, 2, 3 in turn, adds the items without repeats and stops at the last page", async () => {
  const calls = [];
  const pages = {
    1: { items: [{ mangaId: "1", title: "A", thumbnailUrl: null, inLibrary: false }, { mangaId: "2", title: "B", thumbnailUrl: null, inLibrary: true }], hasNextPage: true },
    2: { items: [{ mangaId: "2", title: "B", thumbnailUrl: null, inLibrary: true }, { mangaId: "3", title: "C", thumbnailUrl: null, inLibrary: false }], hasNextPage: true },
    3: { items: [{ mangaId: "4", title: "D", thumbnailUrl: null, inLibrary: false }], hasNextPage: false },
  };
  const pager = new b.BrowsePager((page) => { calls.push(page); return Promise.resolve(pages[page]); });
  assert.equal(pager.hasNextPage, true);
  const first = pager.loadMore();
  // A second call while one is loading waits for the same page (no second request).
  const second = pager.loadMore();
  assert.equal(pager.loading, true);
  await second;
  assert.equal(pager.loading, false);
  await first;
  assert.deepEqual(pager.items.map((i) => i.mangaId), ["1", "2"]);
  await pager.loadMore();
  await pager.loadMore();
  assert.deepEqual(pager.items.map((i) => i.mangaId), ["1", "2", "3", "4"]);
  assert.equal(pager.hasNextPage, false);
  await pager.loadMore();
  assert.deepEqual(calls, [1, 2, 3]);
});

test("a failed page keeps what's loaded, shows the error, and the same page is asked again", async () => {
  let fail = true;
  const calls = [];
  const pager = new b.BrowsePager((page) => {
    calls.push(page);
    if (page === 2 && fail) { fail = false; return Promise.reject(new p.ProtocolError("source_error", "HTTP 503")); }
    return Promise.resolve({ items: [{ mangaId: String(page), title: `T${page}`, thumbnailUrl: null, inLibrary: false }], hasNextPage: page < 3 });
  });
  await pager.loadMore();
  await pager.loadMore();
  assert.equal(pager.error?.code, "source_error");
  assert.deepEqual(pager.items.map((i) => i.mangaId), ["1"]);
  assert.equal(pager.hasNextPage, true);
  await pager.loadMore();
  assert.equal(pager.error, null);
  assert.deepEqual(calls, [1, 2, 2]);
  assert.deepEqual(pager.items.map((i) => i.mangaId), ["1", "2"]);
});

test("a stopped pager ignores answers that arrive late", async () => {
  let resolve;
  const pager = new b.BrowsePager(() => new Promise((r) => { resolve = r; }));
  const loading = pager.loadMore();
  pager.stop();
  resolve({ items: [{ mangaId: "1", title: "A", thumbnailUrl: null, inLibrary: false }], hasNextPage: true });
  await loading;
  assert.deepEqual(pager.items, []);
});

test("paging through the fake phone: popular has 3 pages, latest and search work, a search narrows by title", async () => {
  const { client } = await connected();
  const { sources } = await client.request("sources.list");
  const source = sources[0];
  const pager = new b.BrowsePager((page) => client.request("source.browse", { sourceId: source.sourceId, mode: "popular", query: "", page, filters: null }));
  while (pager.hasNextPage) await pager.loadMore();
  assert.equal(pager.items.length, 60);
  assert.equal(new Set(pager.items.map((i) => i.mangaId)).size, 60);
  const latest = await client.request("source.browse", { sourceId: source.sourceId, mode: "latest", query: "", page: 1, filters: null });
  assert.ok(latest.items.length > 0);
  const search = await client.request("source.browse", { sourceId: source.sourceId, mode: "search", query: "frieren", page: 1, filters: null });
  assert.ok(search.items.length > 0 && search.items.every((i) => /frieren/i.test(i.title)));
  const noLatest = sources.find((s) => !s.supportsLatest);
  await assert.rejects(client.request("source.browse", { sourceId: noLatest.sourceId, mode: "latest", query: "", page: 1, filters: null }), (e) => e.code === "bad_request");
  await assert.rejects(client.request("source.browse", { sourceId: "404", mode: "popular", query: "", page: 1, filters: null }), (e) => e.code === "not_found");
});

// ---------- sources ----------

test("sources: pinned first; pinned only; a filter on name or language; icons or a first letter", async () => {
  const { client } = await connected();
  const { sources } = await client.request("sources.list");
  assert.ok(sources.length >= 4);
  assert.ok(sources[0].pinned);
  assert.ok(sources.some((s) => !s.pinned));
  assert.ok(b.shownSources(sources, true, "").every((s) => s.pinned));
  assert.deepEqual(b.shownSources(sources, false, "  COMICS ").map((s) => s.name), ["Demo Comics"]);
  assert.ok(b.shownSources(sources, false, "ja").every((s) => s.lang === "ja" || /ja/i.test(s.name)));
  assert.equal(b.iconLetter("mangaDex"), "M");
  assert.equal(b.iconLetter("  "), "?");
  const icon = await client.requestBinary("source.icon", { sourceId: sources[0].sourceId });
  assert.ok(icon.bytes.byteLength > 0);
  const withoutIcon = sources.find((s) => s.name === "Plain Source");
  await assert.rejects(client.requestBinary("source.icon", { sourceId: withoutIcon.sourceId }), (e) => e.code === "not_found");
});

// ---------- global search ----------

test("global search: one row per source, filled as each answers, errors per source, at most 4 at a time", async () => {
  const sources = Array.from({ length: 6 }, (_, i) => ({ sourceId: String(i), name: `S${i}`, lang: "en", supportsLatest: true, pinned: i < 2 }));
  const waiting = new Map();
  let inFlight = 0, most = 0;
  const search = (sourceId, query) => new Promise((resolve, reject) => {
    inFlight++; most = Math.max(most, inFlight);
    waiting.set(sourceId, { resolve: (v) => { inFlight--; resolve(v); }, reject: (e) => { inFlight--; reject(e); }, query });
  });
  const updates = [];
  const run = b.globalSearch(sources, "frieren", search, (rows) => updates.push(rows.map((r) => r.state)));
  assert.deepEqual(run.rows.map((r) => r.state), ["loading", "loading", "loading", "loading", "loading", "loading"]);
  await settle();
  assert.equal(waiting.size, 4);
  assert.equal(waiting.get("0").query, "frieren");
  waiting.get("1").resolve({ items: [{ mangaId: "9", title: "Frieren", thumbnailUrl: null, inLibrary: false }], hasNextPage: true });
  await settle();
  assert.equal(run.rows[1].state, "done");
  assert.equal(run.rows[1].items.length, 1);
  assert.equal(waiting.size, 5);
  waiting.get("0").reject(new p.ProtocolError("source_error", "Cloudflare"));
  await settle();
  assert.equal(run.rows[0].state, "error");
  assert.match(run.rows[0].error, /Cloudflare/);
  for (const id of ["2", "3", "4", "5"]) waiting.get(id).resolve({ items: [], hasNextPage: false });
  await run.done;
  assert.ok(most <= 4);
  assert.deepEqual(run.rows.map((r) => r.state), ["error", "done", "done", "done", "done", "done"]);
  assert.ok(updates.length >= 6);
});

test("a cancelled global search sends nothing more and stops updating", async () => {
  const sources = Array.from({ length: 6 }, (_, i) => ({ sourceId: String(i), name: `S${i}`, lang: "en", supportsLatest: true, pinned: false }));
  const asked = [];
  const pending = [];
  const run = b.globalSearch(sources, "x", (id) => { asked.push(id); return new Promise((resolve) => pending.push(resolve)); }, () => { throw new Error("no updates after cancel"); });
  await settle();
  run.cancel();
  for (const resolve of pending) resolve({ items: [], hasNextPage: false });
  await run.done;
  assert.equal(asked.length, 4);
});

test("global search against the fake phone: a broken source fails alone", async () => {
  const { client } = await connected();
  const { sources } = await client.request("sources.list");
  const run = b.globalSearch(sources, "frieren", (sourceId, query) => client.request("source.browse", { sourceId, mode: "search", query, page: 1, filters: null }), () => undefined);
  await run.done;
  const broken = run.rows.find((r) => r.source.name === "Broken Source");
  assert.equal(broken.state, "error");
  assert.ok(run.rows.some((r) => r.state === "done" && r.items.length > 0));
});

// ---------- library ----------

test("library params: add with categories, add with the app's default, remove", () => {
  assert.deepEqual(b.libraryParams("5", true, ["3"]), { mangaId: "5", inLibrary: true, categoryIds: ["3"] });
  assert.deepEqual(b.libraryParams("5", true, []), { mangaId: "5", inLibrary: true, categoryIds: [] });
  assert.deepEqual(b.libraryParams("5", true, null), { mangaId: "5", inLibrary: true, categoryIds: null });
  assert.deepEqual(b.libraryParams("5", false, ["3"]), { mangaId: "5", inLibrary: false, categoryIds: null });
  // Category choices for the picker: the default category isn't one (no box checked means Default).
  assert.deepEqual(b.pickableCategories([{ categoryId: "0", name: "Default", order: 0 }, { categoryId: "4", name: "B", order: 2 }, { categoryId: "3", name: "A", order: 1 }])
    .map((c) => c.categoryId), ["3", "4"]);
});

test("a browsed title opens, reads without being added, then goes in and out of the library with categories", async () => {
  const { client } = await connected();
  const { sources } = await client.request("sources.list");
  const page = await client.request("source.browse", { sourceId: sources[0].sourceId, mode: "popular", query: "", page: 1, filters: null });
  const item = page.items.find((i) => !i.inLibrary);
  const before = (await client.request("library.list")).manga.length;
  const details = await client.request("manga.details", { mangaId: item.mangaId });
  assert.equal(details.inLibrary, false);
  assert.deepEqual(details.categoryIds, []);
  assert.ok(details.chapters.length > 0);
  const cover = await client.requestBinary("manga.cover", { mangaId: item.mangaId, maxWidth: 300 });
  assert.ok(cover.bytes.byteLength > 0);
  const pages = await client.request("chapter.pages", { chapterId: details.chapters[0].chapterId });
  assert.ok(pages.pageCount > 0);
  assert.ok((await client.requestBinary("page.image", { chapterId: details.chapters[0].chapterId, index: 0 })).bytes.byteLength > 0);

  assert.deepEqual(await client.request("manga.library", b.libraryParams(item.mangaId, true, ["3"])), { mangaId: item.mangaId, inLibrary: true, categoryIds: ["3"] });
  const list = await client.request("library.list");
  assert.equal(list.manga.length, before + 1);
  assert.deepEqual(list.manga.find((m) => m.mangaId === item.mangaId).categoryIds, ["3"]);
  assert.equal((await client.request("manga.details", { mangaId: item.mangaId })).inLibrary, true);
  const again = await client.request("source.browse", { sourceId: sources[0].sourceId, mode: "popular", query: "", page: 1, filters: null });
  assert.equal(again.items.find((i) => i.mangaId === item.mangaId).inLibrary, true);
  // Null categories: the app's default (the fake phone's default category).
  assert.deepEqual((await client.request("manga.library", b.libraryParams(item.mangaId, true, null))).categoryIds, []);
  assert.deepEqual(await client.request("manga.library", b.libraryParams(item.mangaId, false, null)), { mangaId: item.mangaId, inLibrary: false, categoryIds: [] });
  assert.equal((await client.request("library.list")).manga.length, before);
  await assert.rejects(client.request("manga.library", b.libraryParams(item.mangaId, true, ["77"])), (e) => e.code === "not_found");
  await assert.rejects(client.request("manga.library", b.libraryParams("999999", true, null)), (e) => e.code === "not_found");
});

test("applying a library change to loaded results marks the title everywhere", () => {
  const rows = [{ items: [{ mangaId: "1", title: "A", thumbnailUrl: null, inLibrary: false }, { mangaId: "2", title: "B", thumbnailUrl: null, inLibrary: false }] }];
  const pagerItems = [{ mangaId: "1", title: "A", thumbnailUrl: null, inLibrary: false }];
  b.markInLibrary([...rows.map((r) => r.items), pagerItems], "1", true);
  assert.equal(rows[0].items[0].inLibrary, true);
  assert.equal(rows[0].items[1].inLibrary, false);
  assert.equal(pagerItems[0].inLibrary, true);
});
