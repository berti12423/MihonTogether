// Browse and search for "My library" (docs/WEB_LIBRARY_PROTOCOL.md, "Browse and search"): wire types, the source
// filters (state, payload for `source.browse`), paging and global search. Pure: no DOM, tested in Node
// (test/browse.test.mjs).
import { Category, Hello, ProtocolError, requestErrorText } from "./protocol";

export const BROWSE_FEATURE = "browse";
export const BROWSE_UNSUPPORTED = "Update Mihon Together on your phone to search your sources.";
/** Global search: sources asked at the same time (the phone handles 4 requests at once). */
export const SEARCH_PARALLEL = 4;

// ---------- wire types ----------

export interface SourceInfo { sourceId: string; name: string; lang: string; supportsLatest: boolean; pinned: boolean }
export interface BrowseItem { mangaId: string; title: string; thumbnailUrl: string | null; inLibrary: boolean }
export interface BrowsePage { items: BrowseItem[]; hasNextPage: boolean }
export type BrowseMode = "popular" | "latest" | "search";
export interface LibraryChange { mangaId: string; inLibrary: boolean; categoryIds: string[] }

export interface SortState { index: number; ascending: boolean }
export type ChildFilter =
  | { type: "text"; name: string; state: string }
  | { type: "checkbox"; name: string; state: boolean }
  | { type: "tristate"; name: string; state: number }
  | { type: "select"; name: string; values: string[]; state: number }
  | { type: "sort"; name: string; values: string[]; state: SortState | null };
export type Filter = { type: "header"; name: string } | { type: "separator" } | ChildFilter
  | { type: "group"; name: string; filters: ChildFilter[] };
/** One filter's state as `source.browse` takes it; a group's is an array with one per child. */
export type FilterValue = string | boolean | number | SortState | null | FilterValue[];

/** Whether the phone can browse its sources (its `hello` lists the feature). */
export function supportsBrowse(hello: Hello | null | undefined): boolean {
  const features = (hello as { features?: unknown } | null | undefined)?.features;
  return Array.isArray(features) && features.includes(BROWSE_FEATURE);
}

// ---------- filters ----------

const isString = (value: unknown): value is string => typeof value === "string";
const bad = (what: string) => new ProtocolError("bad_response", `This source's filters can't be shown (${what})`);

function parseChild(raw: unknown): ChildFilter {
  const f = raw as Record<string, unknown> | null;
  if (!f || typeof f !== "object") throw bad("not a filter");
  const name = String(f.name ?? "");
  switch (f.type) {
    case "text": return { type: "text", name, state: isString(f.state) ? f.state : "" };
    case "checkbox": return { type: "checkbox", name, state: f.state === true };
    case "tristate": return { type: "tristate", name, state: f.state === 1 || f.state === 2 ? f.state : 0 };
    case "select":
    case "sort": {
      if (!Array.isArray(f.values)) throw bad(`${f.type} without values`);
      const values = f.values.map(String);
      if (f.type === "select") return { type: "select", name, values, state: Number.isInteger(f.state) ? Number(f.state) : 0 };
      const s = f.state as { index?: unknown; ascending?: unknown } | null;
      return { type: "sort", name, values, state: s && Number.isInteger(s.index) ? { index: Number(s.index), ascending: s.ascending === true } : null };
    }
    default: throw bad(`type ${String(f.type)}`);
  }
}

/** The `source.filters` result, checked: every filter has a known type (else the panel couldn't send the states back). */
export function parseFilters(result: unknown): Filter[] {
  const list = (result as { filters?: unknown } | null)?.filters;
  if (!Array.isArray(list)) throw bad("no list");
  return list.map((raw): Filter => {
    const f = raw as Record<string, unknown> | null;
    if (f?.type === "header") return { type: "header", name: String(f.name ?? "") };
    if (f?.type === "separator") return { type: "separator" };
    if (f?.type === "group") {
      if (!Array.isArray(f.filters)) throw bad("group without filters");
      return { type: "group", name: String(f.name ?? ""), filters: f.filters.map(parseChild) };
    }
    return parseChild(f);
  });
}

const copy = (value: FilterValue): FilterValue =>
  Array.isArray(value) ? value.map(copy) : value && typeof value === "object" ? { ...value } : value;

/** The source's defaults: one entry per filter, null for header and separator, an array for a group. */
export function defaultFilterState(filters: Filter[]): FilterValue[] {
  return filters.map((f): FilterValue => {
    if (f.type === "header" || f.type === "separator") return null;
    if (f.type === "group") return f.filters.map((c) => copy(c.state));
    return copy(f.state);
  });
}

/** [state] with the value at [path] (filter index, then child index for a group) replaced; [state] is unchanged. */
export function setFilter(state: FilterValue[], path: number[], value: FilterValue): FilterValue[] {
  const [index, ...rest] = path;
  return state.map((entry, i) => (i !== index ? entry : rest.length ? setFilter(entry as FilterValue[], rest, value) : value));
}

const same = (a: FilterValue, b: FilterValue): boolean => JSON.stringify(a) === JSON.stringify(b);

/** The `filters` param of `source.browse`: null while nothing differs from the defaults, else the whole state. */
export function filterPayload(filters: Filter[], state: FilterValue[]): FilterValue[] | null {
  return same(state, defaultFilterState(filters)) ? null : state.map(copy);
}

/** How many filters differ from the defaults (each group child counts). */
export function activeFilterCount(filters: Filter[], state: FilterValue[]): number {
  const defaults = defaultFilterState(filters);
  return filters.reduce((count, f, i) => {
    if (f.type !== "group") return count + (same(state[i], defaults[i]) ? 0 : 1);
    const children = (state[i] ?? []) as FilterValue[], base = defaults[i] as FilterValue[];
    return count + base.filter((value, k) => !same(children[k], value)).length;
  }, 0);
}

/** Tristate: ignore (0) → include (1) → exclude (2) → ignore. */
export const nextTristate = (state: number): number => (state + 1) % 3;

/** A tap on a sort entry, like the app: the chosen one flips direction, another keeps it (ascending with none). */
export function sortClick(state: SortState | null, index: number): SortState {
  if (state && state.index === index) return { index, ascending: !state.ascending };
  return { index, ascending: state?.ascending ?? true };
}

// ---------- sources ----------

/** The source list as shown: pinned only or all, then narrowed by name or language. Order stays the phone's. */
export function shownSources(sources: SourceInfo[], pinnedOnly: boolean, search: string): SourceInfo[] {
  const q = search.trim().toLowerCase();
  return sources.filter((s) => (!pinnedOnly || s.pinned) && (!q || s.name.toLowerCase().includes(q) || s.lang.toLowerCase() === q));
}

/** The letter shown when a source has no icon. */
export const iconLetter = (name: string): string => name.trim().charAt(0).toUpperCase() || "?";

// ---------- paging ----------

/** The pages of one listing (popular, latest, or a search with its filters): page 1, 2, … until there's no next one. */
export class BrowsePager {
  items: BrowseItem[] = [];
  hasNextPage = true;
  loading = false;
  error: ProtocolError | null = null;
  private page = 0;
  private stopped = false;
  private current: Promise<void> | null = null;
  private readonly seen = new Set<string>();

  constructor(private readonly fetch: (page: number) => Promise<BrowsePage>) {}

  /**
   * Loads the next page; while one is loading it returns that one (no second request). Nothing after the last page or
   * once stopped. A failed page is asked again next time.
   */
  loadMore(): Promise<void> {
    if (this.current) return this.current;
    if (!this.hasNextPage || this.stopped) return Promise.resolve();
    this.current = this.load().finally(() => { this.current = null; });
    return this.current;
  }

  private async load(): Promise<void> {
    this.loading = true;
    this.error = null;
    try {
      const result = await this.fetch(this.page + 1);
      if (this.stopped) return;
      this.page++;
      for (const item of result?.items ?? []) {
        if (this.seen.has(item.mangaId)) continue;
        this.seen.add(item.mangaId);
        this.items.push(item);
      }
      this.hasNextPage = result?.hasNextPage === true;
    } catch (error) {
      // Checked by shape: any error with a code (a ProtocolError) keeps it.
      if (!this.stopped) this.error = typeof (error as ProtocolError)?.code === "string" ? error as ProtocolError
        : new ProtocolError("internal", (error as Error)?.message ?? "");
    } finally {
      this.loading = false;
    }
  }

  /** The listing was left or replaced: answers still on their way are dropped. */
  stop(): void { this.stopped = true; }
}

// ---------- global search ----------

export interface SearchRow { source: SourceInfo; state: "loading" | "done" | "error"; items: BrowseItem[]; error: string | null }
export interface GlobalSearch { rows: SearchRow[]; done: Promise<void>; cancel(): void }

/**
 * Searches [sources] for [query], [limit] at a time; each row fills in as its source answers, and a failing source
 * shows its own error. [onUpdate] gets the rows after every answer, until [cancel].
 */
export function globalSearch(sources: SourceInfo[], query: string,
  search: (sourceId: string, query: string) => Promise<BrowsePage>, onUpdate: (rows: SearchRow[]) => void, limit = SEARCH_PARALLEL): GlobalSearch {
  const rows: SearchRow[] = sources.map((source) => ({ source, state: "loading", items: [], error: null }));
  let cancelled = false, next = 0;
  const worker = async (): Promise<void> => {
    while (!cancelled && next < rows.length) {
      const row = rows[next++];
      try {
        const page = await search(row.source.sourceId, query);
        row.items = page?.items ?? [];
        row.state = "done";
      } catch (error) {
        row.error = requestErrorText(error);
        row.state = "error";
      }
      if (!cancelled) onUpdate(rows);
    }
  };
  const done = Promise.all(Array.from({ length: Math.min(limit, rows.length) }, worker)).then(() => undefined);
  return { rows, done, cancel: () => { cancelled = true; } };
}

// ---------- library ----------

/** `manga.library` params: categories only when adding (null = the app's default category setting, [] = Default). */
export function libraryParams(mangaId: string, inLibrary: boolean, categoryIds: string[] | null): { mangaId: string; inLibrary: boolean; categoryIds: string[] | null } {
  return { mangaId, inLibrary, categoryIds: inLibrary ? categoryIds : null };
}

/** The categories to choose from when adding: not the default one (no box checked means Default), by order. */
export function pickableCategories(categories: Category[]): Category[] {
  return categories.filter((c) => c.categoryId !== "0").sort((a, b) => a.order - b.order);
}

/** A title went in or out of the library: every loaded result list shows it. */
export function markInLibrary(lists: BrowseItem[][], mangaId: string, inLibrary: boolean): void {
  for (const list of lists) for (const item of list) if (item.mangaId === mangaId) item.inLibrary = inLibrary;
}
