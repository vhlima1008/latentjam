export type Role = "OWNER" | "MEMBER";

export type ArtworkServerState = "REAL" | "INHERITED" | "GENERATED";
export type ArtworkVisualState = "REAL" | "HERDADO" | "GENERATED";
export type ArtworkRuntimeState = ArtworkVisualState | "LOADING";

export interface ArtworkPalette {
  id: string;
  primaryColor: string;
  secondaryColor: string;
  accentColor: string;
  textColor: string;
  shapeColor: string;
  shapeSecondaryColor: string;
  shapeOpacity: number;
  secondaryShapeOpacity: number;
}

export interface ArtworkCandidate {
  id?: string | null;
  state?: ArtworkServerState | ArtworkVisualState;
  url?: string | null;
  provider?: string | null;
  type?: string | null;
  entityType?: string | null;
  entityId?: string | null;
  sourceEntityType?: string | null;
  sourceEntityId?: string | null;
  representationType?: string | null;
  inherited?: boolean;
  generated?: boolean;
  sourceUrl?: string | null;
  creator?: string | null;
  attribution?: string | null;
  license?: string | null;
  licenseUrl?: string | null;
  mimeType?: string | null;
  width?: number | null;
  height?: number | null;
  storageAllowed?: boolean;
  selectedManually?: boolean;
  paletteId?: string | null;
  palette?: ArtworkPalette | null;
  templateId?: string | null;
  artworkRevision?: number | null;
  fallback?: ArtworkFallback | null;
}

export interface ArtworkDescriptor extends ArtworkCandidate {
  alternatives?: ArtworkCandidate[];
}

export interface ArtworkFallback {
  title: string;
  subtitle: string | null;
  templateId: string;
  paletteId: string;
  palette: ArtworkPalette;
  monogram?: string | null;
}

export interface User {
  id: string;
  username: string;
  role: Role;
  active: boolean;
  passwordChangeRequired: boolean;
}

export interface Track {
  id: string;
  title: string;
  artist: string | null;
  album: string | null;
  albumArtist: string | null;
  genre: string | null;
  year: number | null;
  trackNumber: number | null;
  discNumber: number | null;
  durationMs: number | null;
  mimeType: string;
  coverUrl: string | null;
  artwork?: ArtworkDescriptor | null;
  audioUrl: string;
  favorite: boolean;
}

export interface MetadataArtwork extends ArtworkDescriptor {
  id: string;
  url: string;
  type: string;
  provider: string;
  creator: string | null;
  attribution: string | null;
  license: string | null;
  licenseUrl: string | null;
  mimeType: string | null;
  width: number | null;
  height: number | null;
  storageAllowed: boolean;
  selectedManually: boolean;
}

export interface MetadataArtistSummary {
  id: string;
  name: string;
  sortName: string | null;
  artistType: string | null;
  musicbrainzId: string | null;
  wikidataId: string | null;
  artwork: MetadataArtwork | null;
  localAlbumCount: number;
  localTrackCount: number;
  metadataStatus: string;
}

export interface MetadataAlbumSummary {
  id: string;
  title: string;
  artistId: string | null;
  artistName: string | null;
  releaseType: string | null;
  releaseDate: string | null;
  year: number | null;
  musicbrainzReleaseId: string | null;
  musicbrainzReleaseGroupId: string | null;
  artwork: MetadataArtwork | null;
  localTrackCount: number;
  officialTrackCount: number | null;
  metadataStatus: string;
}

export interface MetadataTrackReference {
  id: string;
}

export interface Artist {
  id?: string;
  name: string;
  trackCount: number;
  coverTrackId: string | null;
  artworkUrl?: string | null;
  artwork?: ArtworkDescriptor | null;
}

export interface Album {
  id?: string;
  name: string;
  artist: string | null;
  year: number | null;
  trackCount: number;
  coverTrackId: string | null;
  artworkUrl?: string | null;
  artwork?: ArtworkDescriptor | null;
}

export interface Playlist {
  id: string;
  name: string;
  keepInSmart: boolean;
  tracks: Track[];
}

export interface HistoryEntry {
  trackId: string;
  startedAtMs: number;
  playedMs: number;
  durationMs: number | null;
  completed: boolean;
  skipped: boolean;
  smartSourced: boolean;
}

export type HomeProfileStatus = "COLD_START" | "READY" | "BUILDING" | "FAILED";

export type HomeSectionType =
  | "SMART_MIXES"
  | "WEEKLY_DISCOVERY"
  | "CONTINUE_LISTENING"
  | "BECAUSE_YOU_LISTENED"
  | "RECOMMENDED_TRACKS"
  | "RECOMMENDED_ARTISTS"
  | "RECOMMENDED_ALBUMS"
  | "REDISCOVER"
  | "RECENTLY_ADDED";

export type HomeFeedItemType = "TRACK" | "MIX" | "ARTIST" | "ALBUM";
export type RecommendationFeedback = "LIKE" | "NOT_INTERESTED";

export interface HomeFeedItem {
  id: string;
  type: HomeFeedItemType;
  title: string;
  description: string | null;
  artworkUrl: string | null;
  artwork?: ArtworkDescriptor | null;
  track: Track | null;
  trackIds: string[];
  mixId: string | null;
  trackCount: number | null;
  durationMs: number | null;
  artistNames: string[];
  artistName?: string | null;
  albumName?: string | null;
  available: boolean;
}

export interface HomeFeedSection {
  id: string;
  type: HomeSectionType;
  title: string;
  description: string | null;
  personalized: boolean;
  items: HomeFeedItem[];
  generatedAt: string;
  refreshAt: string | null;
  context: string | null;
}

export interface HomeFeed {
  generatedAt: string;
  personalized: boolean;
  learningEnabled: boolean;
  profileStatus: HomeProfileStatus;
  sections: HomeFeedSection[];
}

export interface RecommendationMix {
  id: string;
  title: string;
  description: string | null;
  artworkUrl: string | null;
  artwork?: ArtworkDescriptor | null;
  trackCount: number;
  durationMs: number | null;
  artistNames: string[];
  tracks: Track[];
  personalized: boolean;
  generatedAt: string;
  refreshAt: string | null;
  context: string | null;
}

export interface RecommendationRefreshResult {
  status: "BUILDING" | "READY";
  profileStatus: HomeProfileStatus;
  requestedAt: string;
}

export interface Preferences {
  crossfadeEnabled: boolean;
  crossfadeSeconds: number;
  learnFromHabits: boolean;
}

export interface Member extends User {}

export interface AnalysisJob {
  id?: string | null;
  status: "IDLE" | "QUEUED" | "SCANNING" | "RUNNING" | "PAUSED" | "COMPLETED" | "FAILED";
  total: number;
  processed: number;
  metadataProcessed: number;
  succeeded: number;
  failed: number;
  pauseRequested: boolean;
  error?: string | null;
  createdAt?: string | null;
  updatedAt?: string | null;
  finishedAt?: string | null;
}

export class ApiError extends Error {
  constructor(message: string, readonly status: number) {
    super(message);
  }
}

function cookie(name: string): string | undefined {
  return document.cookie
    .split(";")
    .map((part) => part.trim())
    .find((part) => part.startsWith(`${name}=`))
    ?.slice(name.length + 1);
}

function isMutation(method: string): boolean {
  return !["GET", "HEAD", "OPTIONS"].includes(method.toUpperCase());
}

let refreshInFlight: Promise<void> | null = null;

function refreshSession(): Promise<void> {
  if (!refreshInFlight) {
    refreshInFlight = request<void>("/api/auth/refresh", { method: "POST" }, false)
      .finally(() => { refreshInFlight = null; });
  }
  return refreshInFlight;
}

async function request<T>(path: string, init: RequestInit = {}, retry = true): Promise<T> {
  const method = init.method ?? "GET";
  const headers = new Headers(init.headers);
  if (init.body && !headers.has("Content-Type")) headers.set("Content-Type", "application/json");
  if (isMutation(method) && !path.startsWith("/api/auth/login")) {
    const csrf = cookie("lj_csrf");
    if (csrf) headers.set("X-CSRF-Token", decodeURIComponent(csrf));
  }

  const response = await fetch(path, { ...init, method, headers, credentials: "include", cache: "no-store" });
  if (response.status === 401 && retry && !["/api/auth/login", "/api/auth/refresh"].includes(path)) {
    try {
      await refreshSession();
      return request<T>(path, init, false);
    } catch {
      // The original response is the useful auth failure for the caller.
    }
  }
  if (!response.ok) {
    const body = await response.json().catch(() => null) as { error?: string } | null;
    throw new ApiError(body?.error ?? `Request failed (${response.status})`, response.status);
  }
  if (response.status === 204) return undefined as T;
  return response.json() as Promise<T>;
}

export const api = {
  get: <T>(path: string) => request<T>(path),
  post: <T>(path: string, body?: unknown) => request<T>(path, { method: "POST", body: body === undefined ? undefined : JSON.stringify(body) }),
  put: <T>(path: string, body?: unknown) => request<T>(path, { method: "PUT", body: body === undefined ? undefined : JSON.stringify(body) }),
  patch: <T>(path: string, body?: unknown) => request<T>(path, { method: "PATCH", body: body === undefined ? undefined : JSON.stringify(body) }),
  delete: <T>(path: string) => request<T>(path, { method: "DELETE" }),
};
