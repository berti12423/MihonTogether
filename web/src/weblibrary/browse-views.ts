// "My library" Browse pages: /my-library/browse (the phone's sources and a search across them) and
// /my-library/browse/:sourceId (popular, latest, search with the source's filters), plus the Add to library control
// on the title page. Contract: docs/WEB_LIBRARY_PROTOCOL.md, "Browse and search". The connection, requests and the
// cover cache belong to views.ts, which hands them in through [BrowseContext].
import { h, replace } from "../dom";
import {
  activeFilterCount, BROWSE_UNSUPPORTED, BrowseItem, BrowseMode, BrowsePage, BrowsePager, defaultFilterState, Filter, filterPayload,
  FilterValue, globalSearch, GlobalSearch, iconLetter, LibraryChange, libraryParams, markInLibrary, nextTristate, parseFilters,
  pickableCategories, SearchRow, setFilter, shownSources, sortClick, SortState, SourceInfo, supportsBrowse,
} from "./browse";
import { BinaryResult, Category, Hello, MangaDetails, RequestOptions, requestErrorText } from "./protocol";

export interface BrowseContext {
  navigate(path: string): void;
  link(path: string, label: string): HTMLElement;
  request<T>(method: string, params?: Record<string, unknown>, options?: RequestOptions): Promise<T>;
  requestBinary(method: string, params?: Record<string, unknown>, options?: RequestOptions): Promise<BinaryResult>;
  /** A title's cover as a blob URL (cached by views.ts for the connection). */
  cover(manga: { mangaId: string; coverVersion: string }, signal?: AbortSignal): Promise<string | null>;
  blobUrl(result: BinaryResult): string;
  hello(): Hello | null;
  /** The library's categories (null until `library.list` answered). */
  categories(): Category[] | null;
  /** A title went in or out of the library ([wasInLibrary] before), or changed categories. */
  libraryChanged(change: LibraryChange, wasInLibrary: boolean): void;
}

/** Browsed titles have no cover version; one key per title keeps the grid and the title page on one request. */
export const BROWSED_COVER = "?";

interface SourceBrowse {
  mode: BrowseMode;
  query: string;
  /** The source's filters (null until loaded), the panel's draft state, and the state of the listing shown. */
  filters: Filter[] | null;
  filtersError: string | null;
  draft: FilterValue[] | null;
  applied: FilterValue[] | null;
  panelOpen: boolean;
  /** Collapsible filters (groups, sorts) the reader opened or closed, by control id; they stay so through redraws. */
  open: Map<string, boolean>;
  pager: BrowsePager;
  scrollY: number;
}
interface Browse {
  sources: Promise<SourceInfo[]> | null;
  icons: Map<string, Promise<string | null>>;
  perSource: Map<string, SourceBrowse>;
  /** Global search: what's typed, the toggle, the source-list filter, and the search shown. */
  query: string;
  pinnedOnly: boolean | null;
  sourceFilter: string;
  run: { query: string; search: GlobalSearch } | null;
  /** The Browse page on screen redraws the search rows through this (a search outlives a visit to a title). */
  onRun: (() => void) | null;
  /** Where a browsed title was opened from, for its back link. */
  from: Map<string, { path: string; label: string }>;
  scrollY: number;
}
const state: Browse = { sources: null, icons: new Map(), perSource: new Map(), query: "", pinnedOnly: null, sourceFilter: "", run: null, onRun: null, from: new Map(), scrollY: 0 };

/** The connection ended: everything loaded through it goes. */
export function resetBrowse(): void {
  for (const icon of state.icons.values()) icon.then((url) => url && URL.revokeObjectURL(url), () => undefined);
  for (const entry of state.perSource.values()) entry.pager.stop();
  state.run?.search.cancel();
  Object.assign(state, { sources: null, run: null, onRun: null, scrollY: 0 });
  state.icons.clear();
  state.perSource.clear();
  state.from.clear();
}

/** The title page's back link: to where a browsed title was opened, else to the library. */
export function backLink(ctx: BrowseContext, mangaId: string): HTMLElement {
  const from = state.from.get(mangaId);
  return from ? ctx.link(from.path, `← ${from.label}`) : ctx.link("/my-library", "← My library");
}

type View = { element: HTMLElement; stop: () => void };
const unsupported = (ctx: BrowseContext): View => ({
  element: h("div", {}, ctx.link("/my-library", "← My library"), h("h2", {}, "Browse"), h("p", { class: "notice", role: "status" }, BROWSE_UNSUPPORTED)),
  stop: () => undefined,
});

function sources(ctx: BrowseContext): Promise<SourceInfo[]> {
  if (!state.sources) {
    const loading = ctx.request<{ sources: SourceInfo[] }>("sources.list").then((result) => (Array.isArray(result?.sources) ? result.sources : []));
    loading.catch(() => { if (state.sources === loading) state.sources = null; });
    state.sources = loading;
  }
  return state.sources;
}

/** A source's icon, or its first letter while loading and when it has none. */
function sourceIcon(ctx: BrowseContext, source: SourceInfo): HTMLElement {
  const box = h("span", { class: "wl-icon", "aria-hidden": "true" }, iconLetter(source.name));
  let entry = state.icons.get(source.sourceId);
  if (!entry) {
    entry = ctx.requestBinary("source.icon", { sourceId: source.sourceId }).then(ctx.blobUrl, (error) => {
      if (["aborted", "closed", "timeout", "busy"].includes(error?.code)) state.icons.delete(source.sourceId);
      return null;
    });
    state.icons.set(source.sourceId, entry);
  }
  entry.then((url) => { if (url) replace(box, h("img", { src: url, alt: "" })); });
  return box;
}

/** Cover tiles that load their cover when they come near the screen (and cancel when they leave). */
function coverTiles(ctx: BrowseContext, from: () => { path: string; label: string }) {
  const observer = new IntersectionObserver((entries) => {
    for (const entry of entries) {
      const tile = entry.target as HTMLElement & { load?: () => void; cancel?: () => void };
      if (entry.isIntersecting) tile.load?.(); else tile.cancel?.();
    }
  }, { rootMargin: "300px" });
  const tile = (item: BrowseItem): HTMLElement => {
    const path = `/my-library/${item.mangaId}`;
    const placeholder = h("div", { class: "cover empty" });
    const badge = item.inLibrary ? h("span", { class: "tag", title: "In your library" }, "In library") : null;
    const anchor = h("a", { class: "tile wl-tile", href: path, title: item.title, "data-manga": item.mangaId,
      onclick: (event) => { event.preventDefault(); state.from.set(item.mangaId, from()); ctx.navigate(path); } },
    placeholder, badge, h("span", { class: "wl-caption" }, item.title)) as HTMLElement & { load?: () => void; cancel?: () => void };
    let controller: AbortController | null = null, done = false;
    anchor.load = () => {
      if (done || controller) return;
      controller = new AbortController();
      ctx.cover({ mangaId: item.mangaId, coverVersion: BROWSED_COVER }, controller.signal).then((url) => {
        controller = null;
        if (!url) return;
        done = true;
        observer.unobserve(anchor);
        placeholder.replaceWith(h("img", { class: "cover", src: url, alt: "", loading: "lazy" }));
      });
    };
    anchor.cancel = () => { controller?.abort(); controller = null; };
    observer.observe(anchor);
    return anchor;
  };
  return { tile, stop: () => observer.disconnect() };
}

/** Puts the page back where it was when the reader returns from a title. */
function restoreScroll(y: number): void {
  if (y > 0) requestAnimationFrame(() => window.scrollTo(0, y));
}

// ---------- /my-library/browse: sources and global search ----------

export function browseView(ctx: BrowseContext): View {
  if (!supportsBrowse(ctx.hello())) return unsupported(ctx);
  let alive = true;
  const tiles = coverTiles(ctx, () => ({ path: "/my-library/browse", label: "Browse" }));
  const body = h("div", {}, h("p", { class: "muted" }, "Loading your sources…"));
  const input = h("input", { type: "search", placeholder: "Search all sources", maxlength: "200", "aria-label": "Search all sources", enterkeyhint: "search" }) as HTMLInputElement;
  input.value = state.query;
  const pinned = h("input", { type: "checkbox", id: "wl-pinned" }) as HTMLInputElement;
  const form = h("form", { class: "row wl-search", role: "search" }, input, h("button", { type: "submit" }, "Search"),
    h("label", { class: "wl-check", for: "wl-pinned" }, pinned, " Pinned only"));
  const element = h("div", {}, h("div", { class: "row between" }, ctx.link("/my-library", "← My library")), h("h2", {}, "Browse"), form, body);

  let all: SourceInfo[] = [];
  const drawSources = () => {
    const filter = h("input", { type: "search", placeholder: "Filter sources by name or language", maxlength: "60", "aria-label": "Filter sources" }) as HTMLInputElement;
    filter.value = state.sourceFilter;
    const list = h("ul", { class: "wl-sources" });
    const count = h("h3", {});
    const fill = () => {
      const shown = shownSources(all, state.pinnedOnly === true, state.sourceFilter);
      count.textContent = shown.length === all.length ? `${all.length} ${all.length === 1 ? "source" : "sources"}` : `${shown.length} of ${all.length} sources`;
      replace(list, ...shown.map((source) => h("li", {}, h("a", { href: `/my-library/browse/${source.sourceId}`,
        onclick: (event) => { event.preventDefault(); ctx.navigate(`/my-library/browse/${source.sourceId}`); } },
      sourceIcon(ctx, source), h("span", { class: "grow" }, source.name, h("span", { class: "muted small" }, ` ${source.lang.toUpperCase()}`)),
      source.pinned ? h("span", { class: "accent", title: "Pinned", "aria-label": "Pinned" }, "★") : null))));
      if (!shown.length) list.append(h("li", { class: "muted" }, all.length ? "No source matches." : "No sources on your phone. Install extensions in the app (Browse → Extensions)."));
    };
    filter.addEventListener("input", () => { state.sourceFilter = filter.value; fill(); });
    fill();
    replace(body, h("section", { class: "card" }, count, all.length > 8 ? filter : null, list));
  };

  const drawRun = (run: NonNullable<Browse["run"]>) => {
    const sections = new Map<SearchRow, { element: HTMLElement; drawn: string }>();
    const container = h("div", { class: "wl-global" });
    const status = h("p", { class: "muted small", "aria-live": "polite" });
    const update = () => {
      if (!alive) return;
      const rows = run.search.rows;
      const waiting = rows.filter((r) => r.state === "loading").length;
      const found = rows.filter((r) => r.items.length).length;
      status.textContent = waiting ? `Searching ${rows.length} sources… ${rows.length - waiting} answered.`
        : `${found} of ${rows.length} ${rows.length === 1 ? "source" : "sources"} found something.`;
      for (const row of rows) {
        let section = sections.get(row);
        const key = `${row.state}|${row.items.length}|${row.items.filter((i) => i.inLibrary).length}`;
        if (section?.drawn === key) continue;
        const path = `/my-library/browse/${row.source.sourceId}`;
        const open = (event: Event) => {
          event.preventDefault();
          const entry = sourceBrowse(ctx, row.source.sourceId);
          if (entry.mode !== "search" || entry.query !== run.query || entry.applied !== null) resetListing(ctx, row.source.sourceId, entry, "search", run.query, null);
          ctx.navigate(path);
        };
        const head = h("div", { class: "row between wl-rowhead" },
          h("a", { href: path, class: "row wl-sourcelink", onclick: open }, sourceIcon(ctx, row.source), h("strong", {}, row.source.name),
            h("span", { class: "muted small" }, row.source.lang.toUpperCase())),
          h("span", { class: "muted small" }, row.state === "loading" ? "Searching…" : row.state === "done" ? (row.items.length ? `${row.items.length} results` : "No results") : ""));
        const content = row.state === "error" ? h("p", { class: "error small" }, row.error)
          : row.state === "loading" ? h("div", { class: "strip wl-strip-row" }, ...Array.from({ length: 4 }, () => h("div", { class: "tile" }, h("div", { class: "cover empty" }))))
          : row.items.length ? h("div", { class: "strip wl-strip-row" }, ...row.items.map(tiles.tile)) : null;
        const element = h("section", { class: "card wl-result", "aria-label": row.source.name }, head, content);
        if (section) section.element.replaceWith(element);
        else container.append(element);
        sections.set(row, { element, drawn: key });
      }
    };
    run.search.done.then(update);
    update();
    replace(body, h("div", { class: "row between" }, h("p", { class: "small" }, "Results for ", h("strong", {}, `“${run.query}”`)),
      h("button", { class: "secondary", type: "button", onclick: () => { state.run?.search.cancel(); state.run = null; state.onRun = null; state.query = ""; input.value = ""; drawSources(); } }, "Back to sources")),
    status, container);
    return update;
  };

  const startRun = (query: string) => {
    state.run?.search.cancel();
    const shown = shownSources(all, state.pinnedOnly === true, "");
    const search = globalSearch(shown, query, (sourceId, q) => ctx.request<BrowsePage>("source.browse", { sourceId, mode: "search", query: q, page: 1, filters: null }),
      () => state.onRun?.());
    state.run = { query, search };
    state.onRun = drawRun(state.run);
  };
  form.addEventListener("submit", (event) => {
    event.preventDefault();
    const query = input.value.trim();
    state.query = query;
    if (!query) { state.run?.search.cancel(); state.run = null; state.onRun = null; drawSources(); return; }
    startRun(query);
  });
  pinned.addEventListener("change", () => {
    state.pinnedOnly = pinned.checked;
    if (state.run) startRun(state.run.query); else drawSources();
  });

  sources(ctx).then((list) => {
    if (!alive) return;
    all = list;
    // Like the app: pinned only when there are pinned sources.
    state.pinnedOnly ??= list.some((s) => s.pinned);
    pinned.checked = state.pinnedOnly;
    if (state.run) state.onRun = drawRun(state.run); else drawSources();
    restoreScroll(state.scrollY);
  }, (error) => {
    if (!alive) return;
    replace(body, h("p", { class: "error", role: "status" }, requestErrorText(error)),
      h("button", { onclick: () => { ctx.navigate("/my-library/browse"); } }, "Try again"));
  });
  return { element, stop: () => { alive = false; state.onRun = null; state.scrollY = window.scrollY; tiles.stop(); } };
}

// ---------- /my-library/browse/:sourceId: one source ----------

/** The source's page state, kept while connected so going back to it shows the same results. Starts on Popular. */
function sourceBrowse(ctx: BrowseContext, sourceId: string): SourceBrowse {
  let entry = state.perSource.get(sourceId);
  if (!entry) {
    entry = { mode: "popular", query: "", filters: null, filtersError: null, draft: null, applied: null, panelOpen: false, open: new Map(), pager: new BrowsePager(popularOf(ctx, sourceId)), scrollY: 0 };
    state.perSource.set(sourceId, entry);
  }
  return entry;
}
const popularOf = (ctx: BrowseContext, sourceId: string) => (page: number) =>
  ctx.request<BrowsePage>("source.browse", { sourceId, mode: "popular", query: "", page, filters: null });

/** A new listing for the source (a mode, a search, new filters): the old one stops, paging starts at 1. */
function resetListing(ctx: BrowseContext, sourceId: string, entry: SourceBrowse, mode: BrowseMode, query: string, applied: FilterValue[] | null): void {
  entry.pager.stop();
  entry.mode = mode;
  entry.query = query;
  entry.applied = mode === "search" ? applied : null;
  entry.scrollY = 0;
  entry.pager = new BrowsePager(mode === "popular" ? popularOf(ctx, sourceId) : (page) => ctx.request<BrowsePage>("source.browse",
    { sourceId, mode, query: mode === "search" ? query : "", page, filters: mode === "search" ? applied : null }));
}

export function sourceView(ctx: BrowseContext, sourceId: string): View {
  if (!supportsBrowse(ctx.hello())) return unsupported(ctx);
  let alive = true;
  const element = h("div", {}, ctx.link("/my-library/browse", "← Browse"), h("p", { class: "muted" }, "Loading…"));
  let stopInner: () => void = () => undefined;
  sources(ctx).then((list) => {
    if (!alive) return;
    const source = list.find((s) => s.sourceId === sourceId);
    if (!source) {
      replace(element, ctx.link("/my-library/browse", "← Browse"), h("p", { class: "error", role: "status" }, "This source isn't on your phone any more."));
      return;
    }
    stopInner = drawSource(ctx, element, source, () => alive);
  }, (error) => {
    if (!alive) return;
    replace(element, ctx.link("/my-library/browse", "← Browse"), h("p", { class: "error", role: "status" }, requestErrorText(error)));
  });
  return { element, stop: () => { alive = false; stopInner(); } };
}

function drawSource(ctx: BrowseContext, element: HTMLElement, source: SourceInfo, alive: () => boolean): () => void {
  const sourceId = source.sourceId;
  const entry = sourceBrowse(ctx, sourceId);
  const tiles = coverTiles(ctx, () => ({ path: `/my-library/browse/${sourceId}`, label: source.name }));
  const grid = h("div", { class: "grid" });
  const footer = h("div", { class: "center wl-footer", "aria-live": "polite" });
  const sentinel = h("div", { class: "wl-sentinel", "aria-hidden": "true" });
  const modes = h("div", { class: "row", role: "group", "aria-label": "Listing" });
  const panel = h("div", { class: "card wl-filters", id: `wl-filters-${sourceId}` });
  const filterButton = h("button", { type: "button", class: "secondary", "aria-controls": panel.id }) as HTMLButtonElement;
  const input = h("input", { type: "search", placeholder: `Search ${source.name}`, maxlength: "200", "aria-label": `Search ${source.name}`, enterkeyhint: "search" }) as HTMLInputElement;
  input.value = entry.query;
  const form = h("form", { class: "row wl-search", role: "search" }, input, h("button", { type: "submit" }, "Search"), filterButton);

  let shown = 0;
  /** Puts the loaded items in the grid (only the new ones) and the paging state under it. */
  const drawItems = () => {
    const pager = entry.pager;
    if (shown > pager.items.length) { replace(grid); shown = 0; }
    if (pager.items.length > shown) { grid.append(...pager.items.slice(shown).map(tiles.tile)); shown = pager.items.length; }
    const filtersChanged = pager.error?.code === "bad_request" && entry.applied !== null;
    replace(footer,
      pager.loading ? h("p", { class: "muted" }, pager.items.length ? "Loading more…" : "Loading…")
        : pager.error ? h("div", {}, h("p", { class: "error", role: "status" }, requestErrorText(pager.error)),
          h("button", { onclick: () => void more() }, "Try again"),
          filtersChanged ? h("button", { class: "secondary", onclick: () => { entry.filters = null; entry.draft = null; void loadFilters(true); } }, "Reload filters") : null)
        : pager.hasNextPage ? h("button", { class: "secondary", onclick: () => void more() }, "Load more")
        : h("p", { class: "muted small" }, pager.items.length ? "That's everything." : entry.mode === "search" ? "Nothing found." : "This source has nothing to show."));
  };
  const near = () => sentinel.getBoundingClientRect().top < window.innerHeight + 400;
  const more = async () => {
    const pager = entry.pager;
    // One page at a time: a call while one loads (the observer, a click, this page drawn again) waits for that one.
    const loading = pager.loadMore();
    drawItems();
    await loading;
    if (!alive() || pager !== entry.pager) return;
    drawItems();
    // Still at the bottom (a short page): keep going.
    if (!pager.error && pager.hasNextPage && near()) void more();
  };
  const observer = new IntersectionObserver((entries) => { if (entries.some((e) => e.isIntersecting)) void more(); }, { rootMargin: "400px" });

  const drawModes = () => {
    const chip = (mode: BrowseMode, label: string) => h("button", { type: "button", class: entry.mode === mode ? "chip on" : "chip", "aria-pressed": String(entry.mode === mode),
      onclick: () => { if (entry.mode !== mode) { input.value = ""; restart(mode, "", null); } } }, label);
    replace(modes, chip("popular", "Popular"), source.supportsLatest ? chip("latest", "Latest") : null,
      entry.mode === "search" ? h("span", { class: "chip on", "aria-current": "true" }, entry.query ? `Search: ${entry.query}` : "Filtered") : null);
  };
  const restart = (mode: BrowseMode, query: string, applied: FilterValue[] | null) => {
    resetListing(ctx, sourceId, entry, mode, query, applied);
    replace(grid);
    shown = 0;
    drawModes();
    void more();
  };

  // ---- filters panel ----
  const drawFilterButton = () => {
    const count = entry.filters && entry.draft ? activeFilterCount(entry.filters, entry.applied ?? defaultFilterState(entry.filters)) : 0;
    filterButton.textContent = count ? `Filters (${count})` : "Filters";
    filterButton.setAttribute("aria-expanded", String(entry.panelOpen));
    panel.hidden = !entry.panelOpen;
  };
  const loadFilters = async (open: boolean) => {
    if (open) entry.panelOpen = true;
    drawFilterButton();
    if (entry.filters) { drawPanel(); return; }
    replace(panel, h("p", { class: "muted" }, "Loading the filters…"));
    try {
      const filters = parseFilters(await ctx.request("source.filters", { sourceId }));
      if (!alive()) return;
      entry.filters = filters;
      entry.draft = entry.applied && entry.applied.length === filters.length ? entry.applied.map((v) => v) : defaultFilterState(filters);
      entry.filtersError = null;
    } catch (error) {
      if (!alive()) return;
      entry.filtersError = requestErrorText(error);
    }
    drawFilterButton();
    drawPanel();
  };
  const drawPanel = () => {
    if (entry.filtersError || !entry.filters || !entry.draft) {
      replace(panel, h("p", { class: "error", role: "status" }, entry.filtersError ?? "The filters didn't load."),
        h("button", { type: "button", onclick: () => void loadFilters(true) }, "Try again"));
      return;
    }
    const filters = entry.filters;
    if (!filters.length) { replace(panel, h("p", { class: "muted" }, "This source has no filters.")); return; }
    const update = (path: number[], value: FilterValue, redraw = true) => { entry.draft = setFilter(entry.draft!, path, value); if (redraw) drawPanel(); };
    // The panel is drawn again after each change; the control that had focus gets it back.
    const focused = panel.contains(document.activeElement) ? document.activeElement?.id : null;
    const controls = filters.map((filter, i) => filterControl(filter, entry.draft![i], [i], update, `wl-f-${sourceId}-${i}`, entry.open));
    const changed = activeFilterCount(filters, entry.draft);
    replace(panel,
      h("div", { class: "row between wl-filterbar" }, h("strong", {}, "Filters"),
        h("span", {}, h("button", { type: "button", class: "secondary", id: `wl-f-${sourceId}-reset`, onclick: () => { entry.draft = defaultFilterState(filters); drawPanel(); } }, "Reset"),
          h("button", { type: "button", onclick: () => apply() }, changed ? `Apply (${changed})` : "Apply"))),
      h("div", { class: "wl-filterlist" }, ...controls));
    if (focused) document.getElementById(focused)?.focus();
  };
  const apply = () => {
    if (!entry.filters || !entry.draft) return;
    entry.panelOpen = false;
    const query = input.value.trim();
    restart("search", query, filterPayload(entry.filters, entry.draft));
    drawFilterButton();
  };
  filterButton.addEventListener("click", () => {
    if (entry.panelOpen) { entry.panelOpen = false; drawFilterButton(); } else void loadFilters(true);
  });
  form.addEventListener("submit", (event) => {
    event.preventDefault();
    const query = input.value.trim();
    // A search keeps the applied filters (like the app); an empty search with no filters goes back to Popular.
    if (!query && entry.applied === null) { if (entry.mode !== "popular") restart("popular", "", null); return; }
    restart("search", query, entry.applied);
  });

  replace(element, ctx.link("/my-library/browse", "← Browse"),
    h("div", { class: "row wl-sourcehead" }, sourceIcon(ctx, source), h("h2", {}, source.name), h("span", { class: "muted small" }, source.lang.toUpperCase())),
    form, modes, panel, grid, footer, sentinel);
  drawModes();
  drawFilterButton();
  if (entry.panelOpen) void loadFilters(true);
  drawItems();
  observer.observe(sentinel);
  // A page still loading from the last visit is waited for; an empty listing starts.
  if (entry.pager.loading || (!entry.pager.items.length && entry.pager.hasNextPage)) void more();
  restoreScroll(entry.scrollY);
  return () => { entry.scrollY = window.scrollY; observer.disconnect(); tiles.stop(); };
}

const TRISTATE = ["Ignored", "Included", "Excluded"];
const TRISTATE_MARK = ["", "✓", "✕"];

/** One filter's control; [update] gets the new value for [path]. */
function filterControl(filter: Filter, value: FilterValue, path: number[], update: (path: number[], value: FilterValue, redraw?: boolean) => void, id: string,
  open: Map<string, boolean>): HTMLElement {
  /** A collapsible box that remembers whether it's open. */
  const collapsible = (byDefault: boolean, summary: HTMLElement, body: HTMLElement) => {
    const box = h("details", { class: "wl-group", open: open.get(id) ?? byDefault }, summary, body) as HTMLDetailsElement;
    box.addEventListener("toggle", () => open.set(id, box.open));
    return box;
  };
  switch (filter.type) {
    case "header": return h("p", { class: "wl-fheader" }, filter.name);
    case "separator": return h("hr", { class: "wl-fsep" });
    case "text": {
      const input = h("input", { id, type: "text", maxlength: "200" }) as HTMLInputElement;
      input.value = String(value ?? "");
      // Kept in the draft on every key, without redrawing (the field keeps focus).
      input.addEventListener("input", () => update(path, input.value, false));
      return h("div", { class: "wl-field" }, h("label", { for: id }, filter.name), input);
    }
    case "checkbox": {
      const box = h("input", { id, type: "checkbox" }) as HTMLInputElement;
      box.checked = value === true;
      box.addEventListener("change", () => update(path, box.checked));
      return h("label", { class: "wl-check", for: id }, box, ` ${filter.name}`);
    }
    case "tristate": {
      const n = Number(value) || 0;
      return h("button", { id, type: "button", class: `wl-tri s${n}`, "aria-label": `${filter.name}: ${TRISTATE[n]}`, title: `${TRISTATE[n]}. Click to change.`,
        onclick: () => update(path, nextTristate(n)) }, h("span", { class: "wl-trimark", "aria-hidden": "true" }, TRISTATE_MARK[n]), filter.name);
    }
    case "select": {
      const select = h("select", { id, class: "tr-select" }, ...filter.values.map((label, i) => h("option", { value: String(i) }, label))) as HTMLSelectElement;
      select.value = String(value ?? 0);
      select.addEventListener("change", () => update(path, Number(select.value)));
      return h("div", { class: "wl-field" }, h("label", { for: id }, filter.name), select);
    }
    case "sort": {
      const current = value as SortState | null;
      return collapsible(path.length === 1,
        h("summary", {}, filter.name, current ? h("span", { class: "muted small" }, ` • ${filter.values[current.index] ?? ""} ${current.ascending ? "↑" : "↓"}`) : null),
        h("div", { class: "wl-sort", role: "group", "aria-label": filter.name }, ...filter.values.map((label, i) => {
          const on = current?.index === i;
          return h("button", { id: `${id}-${i}`, type: "button", class: on ? "chip on" : "chip", "aria-pressed": String(on),
            "aria-label": on ? `${label}, ${current!.ascending ? "ascending" : "descending"}` : label,
            onclick: () => update(path, sortClick(current, i)) }, on ? `${label} ${current!.ascending ? "↑" : "↓"}` : label);
        })));
    }
    case "group": {
      const values = (value ?? []) as FilterValue[];
      const active = filter.filters.filter((child, k) => JSON.stringify(values[k]) !== JSON.stringify(child.state)).length;
      return collapsible(false,
        h("summary", {}, filter.name, active ? h("span", { class: "muted small" }, ` • ${active} set`) : null),
        h("div", { class: filter.filters.every((c) => c.type === "tristate" || c.type === "checkbox") ? "wl-tris" : "wl-filterlist" },
          ...filter.filters.map((child, k) => filterControl(child, values[k], [...path, k], update, `${id}-${k}`, open))));
    }
  }
}

// ---------- the title page: Add to library ----------

/** Add to library / In library with a category choice; null when the phone can't do it (older phones). */
export function libraryControl(ctx: BrowseContext, manga: MangaDetails): HTMLElement | null {
  if (typeof manga.inLibrary !== "boolean" || !supportsBrowse(ctx.hello())) return null;
  const box = h("div", { class: "wl-libctl" });
  let busy = false, picking = false, problem: string | null = null;

  const save = async (inLibrary: boolean, categoryIds: string[] | null) => {
    busy = true; problem = null; draw();
    const wasInLibrary = manga.inLibrary === true;
    try {
      const result = await ctx.request<LibraryChange>("manga.library", libraryParams(manga.mangaId, inLibrary, categoryIds));
      manga.inLibrary = result.inLibrary === true;
      manga.categoryIds = Array.isArray(result.categoryIds) ? result.categoryIds : [];
      picking = false;
      markInLibrary([...[...state.perSource.values()].map((e) => e.pager.items), ...(state.run?.search.rows.map((r) => r.items) ?? [])], manga.mangaId, manga.inLibrary);
      ctx.libraryChanged({ mangaId: manga.mangaId, inLibrary: manga.inLibrary, categoryIds: manga.categoryIds }, wasInLibrary);
    } catch (error) {
      problem = requestErrorText(error);
    }
    busy = false;
    draw();
  };

  const picker = (categories: Category[]) => {
    const chosen = new Set(manga.inLibrary ? manga.categoryIds ?? [] : []);
    const boxes = categories.map((c) => {
      const input = h("input", { type: "checkbox", id: `wl-cat-${c.categoryId}`, value: c.categoryId }) as HTMLInputElement;
      input.checked = chosen.has(c.categoryId);
      input.addEventListener("change", () => { if (input.checked) chosen.add(c.categoryId); else chosen.delete(c.categoryId); });
      return h("label", { class: "wl-check", for: input.id }, input, ` ${c.name}`);
    });
    return h("fieldset", { class: "wl-picker" }, h("legend", {}, manga.inLibrary ? "Categories" : "Add to which categories?"),
      ...boxes, h("p", { class: "muted small" }, "None checked: the Default category."),
      h("div", { class: "row" },
        h("button", { type: "button", disabled: busy, onclick: () => void save(true, [...chosen]) }, manga.inLibrary ? "Save" : "Add"),
        h("button", { type: "button", class: "secondary", disabled: busy, onclick: () => { picking = false; draw(); } }, "Cancel")));
  };

  const draw = () => {
    const categories = pickableCategories(ctx.categories() ?? []);
    const names = (manga.categoryIds ?? []).map((id) => categories.find((c) => c.categoryId === id)?.name).filter(Boolean);
    const error = problem ? h("p", { class: "error small", role: "status" }, problem) : null;
    if (picking && categories.length) { replace(box, picker(categories), error); return; }
    if (manga.inLibrary) {
      replace(box, h("div", { class: "row" },
        h("span", { class: "wl-inlib", role: "status" }, "✓ In library", names.length ? h("span", { class: "muted small" }, ` • ${names.join(", ")}`) : null),
        categories.length ? h("button", { type: "button", class: "secondary", disabled: busy, onclick: () => { picking = true; draw(); } }, "Edit categories") : null,
        h("button", { type: "button", class: "danger secondary", disabled: busy, onclick: () => void save(false, null) }, busy ? "Saving…" : "Remove from library")), error);
    } else {
      replace(box, h("div", { class: "row" },
        h("button", { type: "button", disabled: busy, onclick: () => { if (categories.length) { picking = true; draw(); } else void save(true, null); } },
          busy ? "Adding…" : "Add to library"),
        h("span", { class: "muted small" }, "Saved on your phone.")), error);
    }
  };
  draw();
  return box;
}
