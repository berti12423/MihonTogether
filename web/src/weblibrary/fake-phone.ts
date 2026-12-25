// Development only: a fake phone that answers the "My library" protocol with demo data. The tests drive it directly;
// local (emulator) builds can connect to it through a real in-page WebRTC loopback (see dev-loopback.ts).
// Production builds never include it (build.mjs sets __DEV_TOOLS__ to false there and the bundle is checked).
import { encodeChunks, PROTOCOL_VERSION } from "./protocol";

export interface FakeImage { contentType: string; bytes: Uint8Array }
export interface FakePhoneOptions {
  /** Makes the bytes of a cover, page or source icon; the default is a tiny grey GIF. */
  image?: (kind: "cover" | "page" | "icon", key: string, index: number) => Promise<FakeImage> | FakeImage;
  /** Extra delay per request in ms, to see loading states. */
  delayMs?: number;
  chunkSize?: number;
  /** What `hello` lists; the default has Browse. `[]` is an older phone (no `features`, browse methods unknown). */
  features?: string[];
}

// 1x1 grey GIF.
const PIXEL = new Uint8Array([71, 73, 70, 56, 57, 97, 1, 0, 1, 0, 128, 0, 0, 128, 128, 128, 0, 0, 0, 33, 249, 4, 0, 0, 0, 0, 0, 44, 0, 0, 0, 0, 1, 0, 1, 0, 0, 2, 2, 68, 1, 0, 59]);

const TITLES = [
  ["Frieren", "Yamada Kanehito", "rtl"], ["Dungeon Meshi", "Kui Ryouko", "rtl"], ["Solo Leveling", "Chugong", "webtoon"],
  ["Witch Hat Atelier", "Shirahama Kamome", "rtl"], ["Blue Period", "Yamaguchi Tsubasa", "rtl"], ["Omniscient Reader", "Sing Shong", "webtoon"],
  ["Vinland Saga", "Yukimura Makoto", "rtl"], ["The Apothecary Diaries", "Natsu Hyuuga", "rtl"], ["Tower of God", "SIU", "vertical"],
  ["Chainsaw Man", "Fujimoto Tatsuki", "rtl"], ["Lore Olympus", null, "webtoon"], ["Asterix", "René Goscinny", "ltr"],
] as const;
const CATEGORIES = [{ categoryId: "0", name: "Default", order: 0 }, { categoryId: "3", name: "Reading", order: 1 }, { categoryId: "4", name: "Webtoons", order: 2 }];
const LIBRARY_SOURCE = { sourceId: "2499283573021220255", name: "Demo source" };

// ---------- Browse: sources, their filters and their catalogues ----------

type FakeFilter = Record<string, unknown>;
const GENRES = ["Action", "Comedy", "Drama", "Fantasy", "Romance", "Slice of life"];
/** Every filter type of the protocol, including a group with each child type. */
const ALL_FILTERS: FakeFilter[] = [
  { type: "header", name: "Text search ignores the filters below" },
  { type: "text", name: "Author", state: "" },
  { type: "checkbox", name: "Completed only", state: false },
  { type: "tristate", name: "Colored", state: 0 },
  { type: "select", name: "Type", values: ["Any", "Manga", "Manhwa", "Manhua"], state: 0 },
  { type: "separator" },
  { type: "sort", name: "Sort by", values: ["Popularity", "Latest update", "Title"], state: { index: 0, ascending: false } },
  { type: "group", name: "Genres", filters: GENRES.map((name) => ({ type: "tristate", name, state: 0 })) },
  { type: "group", name: "More", filters: [
    { type: "text", name: "Tag", state: "" }, { type: "checkbox", name: "Oneshots", state: false },
    { type: "select", name: "Year", values: ["Any", "2026", "2025", "Older"], state: 0 }, { type: "sort", name: "Order", values: ["Rating", "Views"], state: null },
  ] },
];
const SOURCES = [
  { sourceId: "7001", name: "Demo Comics", lang: "en", supportsLatest: true, pinned: true, filters: ALL_FILTERS, icon: true, broken: false },
  { sourceId: "7002", name: "Demo Scans", lang: "en", supportsLatest: true, pinned: true, icon: true, broken: false,
    filters: [{ type: "sort", name: "Sort", values: ["Popular", "New"], state: { index: 0, ascending: true } }, { type: "checkbox", name: "Completed only", state: false }] },
  { sourceId: "7003", name: "Broken Source", lang: "en", supportsLatest: true, pinned: false, filters: [], icon: true, broken: true },
  { sourceId: "7004", name: "Plain Source", lang: "en", supportsLatest: false, pinned: false, filters: [], icon: false, broken: false },
  { sourceId: "7005", name: "Raw Manga JP", lang: "ja", supportsLatest: true, pinned: false, filters: ALL_FILTERS, icon: true, broken: false },
];
const PER_SOURCE = 60;
const PER_PAGE = 20;
/** A browsed title: `2000 + source × 100 + k`; library titles are 100–111. */
const browsedId = (sourceIndex: number, k: number) => String(2000 + sourceIndex * 100 + k);

interface TitleInfo { mangaId: string; title: string; author: string | null; mode: string; sourceId: string; sourceName: string; completed: boolean }
function titleInfo(mangaId: string): TitleInfo | null {
  const n = Number(mangaId);
  if (!/^\d+$/.test(mangaId) || !Number.isInteger(n)) return null;
  if (n >= 100 && n < 100 + TITLES.length) {
    const [title, author, mode] = TITLES[n - 100];
    return { mangaId, title, author, mode, sourceId: LIBRARY_SOURCE.sourceId, sourceName: LIBRARY_SOURCE.name, completed: false };
  }
  const sourceIndex = Math.floor((n - 2000) / 100), k = (n - 2000) % 100;
  if (n < 2000 || sourceIndex >= SOURCES.length || k >= PER_SOURCE) return null;
  const [base, author, mode] = TITLES[k % TITLES.length];
  const round = Math.floor(k / TITLES.length);
  return { mangaId, title: round ? `${base} ${round + 1}` : base, author, mode, sourceId: SOURCES[sourceIndex].sourceId,
    sourceName: SOURCES[sourceIndex].name, completed: k % 3 === 0 };
}

/** Checks a `filters` param against [filters] like the phone: same length, each state of the right type and range. */
function validState(filter: FakeFilter, state: unknown): boolean {
  const values = filter.values as string[] | undefined;
  switch (filter.type) {
    case "header": case "separator": return state === null;
    case "text": return typeof state === "string";
    case "checkbox": return typeof state === "boolean";
    case "tristate": return state === 0 || state === 1 || state === 2;
    case "select": return Number.isInteger(state) && (state as number) >= 0 && (state as number) < values!.length;
    case "sort": {
      if (state === null) return true;
      const s = state as { index?: unknown; ascending?: unknown };
      return typeof s === "object" && Number.isInteger(s.index) && (s.index as number) >= 0 && (s.index as number) < values!.length && typeof s.ascending === "boolean";
    }
    case "group": {
      const children = filter.filters as FakeFilter[];
      return Array.isArray(state) && state.length === children.length && children.every((c, i) => validState(c, state[i]));
    }
    default: return false;
  }
}

export class FakePhone {
  private helloDone = false;
  readonly progress: Array<{ chapterId: string; lastPageRead: number; read: boolean }> = [];
  private readonly read = new Map<string, { lastPageRead: number; read: boolean }>();
  /** Library titles and their categories (empty = default). */
  private readonly library = new Map<string, string[]>(TITLES.map(([, , mode], i) =>
    [String(100 + i), mode === "webtoon" || mode === "vertical" ? ["4"] : i % 2 ? ["3"] : []]));
  private readonly added = new Map<string, number>();

  constructor(
    private readonly sendText: (text: string) => void,
    private readonly sendBinary: (frame: Uint8Array) => void,
    private readonly options: FakePhoneOptions = {},
  ) {}

  private get browse(): boolean { return (this.options.features ?? ["browse"]).includes("browse"); }

  private async sendImage(id: number, kind: "cover" | "page" | "icon", key: string, index: number): Promise<void> {
    const image = await (this.options.image?.(kind, key, index) ?? { contentType: "image/gif", bytes: PIXEL });
    const frames = encodeChunks(id, image.bytes, this.options.chunkSize);
    this.sendText(JSON.stringify({ id, result: { contentType: image.contentType, size: image.bytes.byteLength, chunks: frames.length } }));
    frames.forEach((frame) => this.sendBinary(frame));
  }

  /** One message from the browser. */
  async handle(text: string): Promise<void> {
    let request: { id: number; method: string; params: Record<string, unknown> };
    try { request = JSON.parse(text); } catch { return; }
    if (this.options.delayMs) await new Promise((resolve) => setTimeout(resolve, this.options.delayMs));
    const fail = (code: string, message: string) => this.sendText(JSON.stringify({ id: request.id, error: { code, message } }));
    const ok = (result: unknown) => this.sendText(JSON.stringify({ id: request.id, result }));
    const params = request.params ?? {};
    if (request.method === "hello") {
      if (params.protocol !== PROTOCOL_VERSION) return fail("unsupported_protocol", "Protocol 1 only");
      this.helloDone = true;
      const features = this.options.features ?? ["browse"];
      return ok({ protocol: PROTOCOL_VERSION, deviceName: "Demo phone", appBuild: 8300, librarySize: this.library.size, ...(features.length ? { features } : {}) });
    }
    if (!this.helloDone) return fail("bad_request", "Say hello first");
    const browseOnly = ["sources.list", "source.icon", "source.filters", "source.browse", "manga.library"];
    if (!this.browse && browseOnly.includes(request.method)) return fail("bad_request", `Unknown method ${request.method}`);
    const source = () => SOURCES.findIndex((s) => s.sourceId === String(params.sourceId ?? ""));
    switch (request.method) {
      case "library.list":
        return ok({
          categories: CATEGORIES,
          manga: [...this.library].map(([mangaId, categoryIds], i) => {
            const info = titleInfo(mangaId)!;
            const n = Number(mangaId) - 100;
            return { mangaId, title: info.title, author: info.author, sourceId: info.sourceId, sourceName: info.sourceName, unread: Math.abs(n) % 4,
              downloaded: Math.abs(n) % 3, categoryIds, coverVersion: "1", lastRead: i % 2 ? Date.now() - i * 3_600_000 : null,
              dateAdded: this.added.get(mangaId) ?? Date.now() - i * 86_400_000 };
          }),
        });
      case "manga.details": {
        const info = titleInfo(String(params.mangaId ?? ""));
        if (!info) return fail("not_found", `Manga ${String(params.mangaId)} isn't in the library`);
        const inLibrary = this.library.has(info.mangaId);
        return ok({
          mangaId: info.mangaId, title: info.title, author: info.author, artist: info.author,
          description: `A demo title served by the fake phone.\nReading mode: ${info.mode}.`,
          status: info.completed ? "completed" : "ongoing", genres: ["Demo", "Adventure"], sourceName: info.sourceName, url: null, readingMode: info.mode,
          chapters: Array.from({ length: 6 }, (_, k) => {
            const n = 6 - k, chapterId = `${info.mangaId}${String(n).padStart(3, "0")}`, saved = this.read.get(chapterId);
            return { chapterId, name: `Chapter ${n}`, number: n, scanlator: "Demo scans", read: saved?.read ?? (inLibrary && n <= 2), bookmark: false,
              lastPageRead: saved?.lastPageRead ?? 0, downloaded: inLibrary && n % 2 === 0, dateUpload: Date.now() - k * 7 * 86_400_000 };
          }),
          ...(this.browse ? { inLibrary, categoryIds: this.library.get(info.mangaId) ?? [] } : {}),
        });
      }
      case "chapter.pages": {
        const chapterId = String(params.chapterId ?? "");
        const n = Number(chapterId.slice(-3));
        if (!/^\d{6,7}$/.test(chapterId) || !titleInfo(chapterId.slice(0, -3)) || n < 1 || n > 6) return fail("not_found", "No such chapter");
        return ok({ chapterId, pageCount: 8, downloaded: true });
      }
      case "manga.cover": {
        const key = String(params.mangaId ?? "");
        if (!titleInfo(key)) return fail("not_found", "No such image");
        return this.sendImage(request.id, "cover", key, 0);
      }
      case "page.image": {
        const index = Number(params.index);
        if (!(index >= 0 && index < 8)) return fail("not_found", "No such image");
        return this.sendImage(request.id, "page", String(params.chapterId), index);
      }
      case "chapter.progress": {
        const entry = { chapterId: String(params.chapterId), lastPageRead: Number(params.lastPageRead), read: params.read === true };
        this.progress.push(entry);
        const before = this.read.get(entry.chapterId);
        this.read.set(entry.chapterId, { lastPageRead: entry.lastPageRead, read: entry.read || before?.read === true });
        return ok({ ok: true });
      }
      case "sources.list":
        return ok({ sources: SOURCES.map(({ sourceId, name, lang, supportsLatest, pinned }) => ({ sourceId, name, lang, supportsLatest, pinned })) });
      case "source.icon": {
        const i = source();
        if (i < 0 || !SOURCES[i].icon) return fail("not_found", "No icon");
        return this.sendImage(request.id, "icon", SOURCES[i].name, i);
      }
      case "source.filters": {
        const i = source();
        if (i < 0) return fail("not_found", "No such source");
        return ok({ filters: structuredClone(SOURCES[i].filters) });
      }
      case "source.browse": {
        const i = source();
        if (i < 0) return fail("not_found", "No such source");
        const s = SOURCES[i];
        const mode = params.mode, page = Number(params.page);
        if (!(mode === "popular" || mode === "search" || (mode === "latest" && s.supportsLatest)) || !Number.isInteger(page) || page < 1) {
          return fail("bad_request", "Bad mode or page");
        }
        const filters = mode === "search" ? params.filters ?? null : null;
        if (filters !== null && (!Array.isArray(filters) || filters.length !== s.filters.length || !s.filters.every((f, k) => validState(f, filters[k])))) {
          return fail("bad_request", "The source's filters changed, reload them");
        }
        if (s.broken) return fail("source_error", "HTTP 503: Cloudflare check");
        let titles = Array.from({ length: PER_SOURCE }, (_, k) => titleInfo(browsedId(i, k))!);
        if (mode === "latest") titles.reverse();
        if (mode === "search") {
          const query = String(params.query ?? "").trim().toLowerCase();
          if (query) titles = titles.filter((t) => t.title.toLowerCase().includes(query));
          const completedOnly = Array.isArray(filters) && s.filters.some((f, k) => f.name === "Completed only" && filters[k] === true);
          if (completedOnly) titles = titles.filter((t) => t.completed);
          const sortAt = s.filters.findIndex((f) => f.type === "sort");
          const sort = Array.isArray(filters) && sortAt >= 0 ? filters[sortAt] as { index: number; ascending: boolean } | null : null;
          if (sort && (s.filters[sortAt].values as string[])[sort.index] === "Title") {
            titles.sort((a, b) => a.title.localeCompare(b.title));
            if (!sort.ascending) titles.reverse();
          }
        }
        const items = titles.slice((page - 1) * PER_PAGE, page * PER_PAGE).map((t) => ({
          mangaId: t.mangaId, title: t.title, thumbnailUrl: `https://example.invalid/${t.mangaId}.jpg`, inLibrary: this.library.has(t.mangaId),
        }));
        return ok({ items, hasNextPage: page * PER_PAGE < titles.length });
      }
      case "manga.library": {
        const mangaId = String(params.mangaId ?? "");
        if (!titleInfo(mangaId)) return fail("not_found", "No such title");
        if (params.inLibrary !== true) {
          this.library.delete(mangaId);
          return ok({ mangaId, inLibrary: false, categoryIds: [] });
        }
        const requested = params.categoryIds;
        if (requested !== null && requested !== undefined && !Array.isArray(requested)) return fail("bad_request", "categoryIds");
        const ids = ((requested ?? []) as unknown[]).map(String);
        if (ids.some((id) => !CATEGORIES.some((c) => c.categoryId === id))) return fail("not_found", "No such category");
        const categoryIds = ids.filter((id) => id !== "0");
        if (!this.library.has(mangaId)) this.added.set(mangaId, Date.now());
        this.library.set(mangaId, categoryIds);
        return ok({ mangaId, inLibrary: true, categoryIds });
      }
      default:
        return fail("bad_request", `Unknown method ${request.method}`);
    }
  }
}
