import { useCallback, useEffect, useMemo, useState, type FormEvent, type ReactNode } from "react";
import { toast } from "sonner";
import { api, ApiError, type Album, type AnalysisJob, type Artist, type HistoryEntry, type HomeFeed, type Member, type MetadataAlbumSummary, type MetadataArtistSummary, type MetadataTrackReference, type Playlist, type Preferences, type RecommendationFeedback, type RecommendationMix, type RecommendationRefreshResult, type Track, type User } from "./api";
import { PlayerProvider, usePlayer } from "./player";
import { ThemeProvider, useTheme, type ThemePreference } from "./theme";
import { Artwork } from "./components/music/artwork";
import { TrackRow } from "./components/music/track-row";
import { ArtistCard } from "./components/music/artist-card";
import { AlbumCard } from "./components/music/album-card";
import { PlaylistCard } from "./components/music/playlist-card";
import { RecommendationSection } from "./components/music/recommendation-section";
import { GlassSurface } from "./components/one-ui/glass-surface";
import { PageHeader } from "./components/one-ui/page-header";
import { EmptyState } from "./components/one-ui/empty-state";
import { SettingsGroup, SettingsItem } from "./components/one-ui/settings-group";
import { Button } from "./components/ui/button";
import { Dialog, DialogContent, DialogDescription, DialogTitle } from "./components/ui/dialog";
import { DropdownMenu, DropdownMenuContent, DropdownMenuItem, DropdownMenuLabel, DropdownMenuSeparator, DropdownMenuTrigger } from "./components/ui/dropdown-menu";
import { IconTooltipButton } from "./components/ui/icon-tooltip-button";
import { ScrollArea } from "./components/ui/scroll-area";
import { Slider } from "./components/ui/slider";
import { Switch } from "./components/ui/switch";
import { Toaster } from "./components/ui/sonner";
import { Tooltip, TooltipContent, TooltipProvider, TooltipTrigger } from "./components/ui/tooltip";
import { AudioLinesIcon } from "./components/ui/audio-lines";
import { ArrowDownIcon } from "./components/ui/arrow-down";
import { ArrowLeftIcon } from "./components/ui/arrow-left";
import { ArrowRightIcon } from "./components/ui/arrow-right";
import { ArrowUpIcon } from "./components/ui/arrow-up";
import { Disc3Icon } from "./components/ui/disc-3";
import { HeartIcon } from "./components/ui/heart";
import { HistoryIcon } from "./components/ui/history";
import { HomeIcon } from "./components/ui/home";
import { LayersIcon } from "./components/ui/layers";
import { LogoutIcon } from "./components/ui/logout";
import { PauseIcon } from "./components/ui/pause";
import { PlayIcon } from "./components/ui/play";
import { PlusIcon } from "./components/ui/plus";
import { RotateCWIcon } from "./components/ui/rotate-cw";
import { SearchIcon } from "./components/ui/search";
import { SettingsIcon } from "./components/ui/settings";
import { SparklesIcon } from "./components/ui/sparkles";
import { UsersRoundIcon } from "./components/ui/users-round";
import { VolumeIcon } from "./components/ui/volume";
import { WaypointsIcon } from "./components/ui/waypoints";
import { XIcon } from "./components/ui/x";

type Page = "home" | "mix" | "search" | "tracks" | "artists" | "albums" | "favorites" | "playlists" | "history" | "library" | "settings" | "admin" | "password";
type IconName = "home" | "search" | "music" | "artists" | "albums" | "favorites" | "playlists" | "history" | "settings" | "admin";
type ArtistTrackPage = { artistId: string; nextOffset: number };
const pageLabels: Record<Page, string> = {
  home: "Para você", mix: "Mix", search: "Pesquisar", tracks: "Músicas", artists: "Artistas", albums: "Álbuns",
  favorites: "Favoritos", playlists: "Playlists", history: "Histórico", library: "Biblioteca",
  settings: "Configurações", admin: "Administração", password: "Alterar senha",
};
const iconMap = {
  home: HomeIcon, search: SearchIcon, music: AudioLinesIcon, artists: UsersRoundIcon, albums: Disc3Icon,
  favorites: HeartIcon, playlists: LayersIcon, history: HistoryIcon, settings: SettingsIcon, admin: SettingsIcon,
};
const desktopNavigation: { page: Page; label: string; icon: IconName }[] = [
  { page: "home", label: "Para você", icon: "home" },
  { page: "search", label: "Pesquisar", icon: "search" },
  { page: "tracks", label: "Músicas", icon: "music" },
  { page: "artists", label: "Artistas", icon: "artists" },
  { page: "albums", label: "Álbuns", icon: "albums" },
  { page: "favorites", label: "Favoritos", icon: "favorites" },
  { page: "playlists", label: "Playlists", icon: "playlists" },
  { page: "history", label: "Histórico", icon: "history" },
];
const validPages = new Set<Page>(Object.keys(pageLabels) as Page[]);

function Icon({ name, size = 18, className }: { name: IconName; size?: number; className?: string }) {
  const Component = iconMap[name];
  return <Component size={size} className={className} aria-hidden="true" />;
}

function RecommendationIndicator() {
  return (
    <span className="recommendation-indicator" role="img" aria-label="Faixa recomendada por IA">
      <SparklesIcon className="recommendation-indicator-icon" size={14} aria-hidden="true" />
    </span>
  );
}

function routeFromLocation(): { page: Page; query: string; mixId: string | null } {
  const hash = window.location.hash.replace(/^#\/?/u, "");
  const [route = "home", query = ""] = hash.split("?", 2);
  const [candidateRoute = "home", encodedMixId] = route.split("/", 2);
  const candidate = candidateRoute as Page;
  const page = candidate === "mix" ? (encodedMixId ? "mix" : "home") : validPages.has(candidate) ? candidate : "home";
  let mixId: string | null = null;
  if (page === "mix" && encodedMixId) {
    try { mixId = decodeURIComponent(encodedMixId); }
    catch { return { page: "home", query: "", mixId: null }; }
  }
  return {
    page,
    query: new URLSearchParams(query).get("q") ?? "",
    mixId,
  };
}

function writeRoute(page: Page, query = "", replace = false, routeId?: string) {
  const suffix = page === "search" && query ? "?q=" + encodeURIComponent(query) : "";
  const method = replace ? "replaceState" : "pushState";
  const route = page === "mix" && routeId ? `mix/${encodeURIComponent(routeId)}` : page;
  window.history[method]({ page, routeId }, "", "#/" + route + suffix);
}

function errorForUser(reason: unknown, fallback: string): string {
  if (reason instanceof ApiError && reason.status < 500) return reason.message;
  console.error(fallback, reason);
  return fallback;
}

function tracksUrl({ limit, offset = 0, query, ids }: { limit?: number; offset?: number; query?: string; ids?: string[] }) {
  const params = new URLSearchParams();
  if (ids) params.set("ids", ids.join(","));
  else {
    params.set("limit", String(limit ?? 200));
    params.set("offset", String(offset));
    if (query) params.set("q", query);
  }
  return "/api/library/tracks?" + params.toString();
}

function normalizedEntityName(value: string) {
  return value.normalize("NFD").replace(/[\u0300-\u036f]/gu, "").toLocaleLowerCase("pt-BR").trim().replace(/\s+/gu, " ");
}

function artistSummaries(metadata: MetadataArtistSummary[]): Artist[] {
  return metadata.map((artist) => {
    return {
      id: artist.id,
      name: artist.name,
      trackCount: artist.localTrackCount,
      coverTrackId: null,
      artworkUrl: artist.artwork?.url ?? null,
      artwork: artist.artwork,
    };
  });
}

function albumSummaries(metadata: MetadataAlbumSummary[], local: Album[]): Album[] {
  const byAlbumArtist = new Map(local.map((album) => [`${normalizedEntityName(album.name)}\u0000${normalizedEntityName(album.artist ?? "")}`, album]));
  const localByTitle = new Map<string, Album[]>();
  local.forEach((album) => {
    const key = normalizedEntityName(album.name);
    localByTitle.set(key, [...(localByTitle.get(key) ?? []), album]);
  });
  return metadata.map((album) => {
    const key = `${normalizedEntityName(album.title)}\u0000${normalizedEntityName(album.artistName ?? "")}`;
    const sameTitle = localByTitle.get(normalizedEntityName(album.title)) ?? [];
    const fallback = byAlbumArtist.get(key) ?? (sameTitle.length === 1 ? sameTitle[0] : undefined);
    return {
      id: album.id,
      name: album.title,
      artist: album.artistName ?? fallback?.artist ?? null,
      year: album.year ?? fallback?.year ?? null,
      trackCount: album.localTrackCount,
      coverTrackId: fallback?.coverTrackId ?? null,
      artworkUrl: album.artwork?.url ?? null,
      artwork: album.artwork,
    };
  });
}

async function loadArtistSummaries(limit: number, offset = 0): Promise<Artist[]> {
  const [localResult, metadataResult] = await Promise.allSettled([
    api.get<Artist[]>(`/api/library/artists?limit=${limit}&offset=${offset}`),
    api.get<MetadataArtistSummary[]>(`/api/artists?limit=${limit}&offset=${offset}`),
  ]);
  if (metadataResult.status === "fulfilled" && metadataResult.value.length) {
    return artistSummaries(metadataResult.value);
  }
  if (localResult.status === "fulfilled") return localResult.value;
  if (metadataResult.status === "fulfilled") return [];
  throw localResult.reason;
}

async function loadAlbumSummaries(limit: number, offset = 0): Promise<Album[]> {
  const [localResult, metadataResult] = await Promise.allSettled([
    api.get<Album[]>(`/api/library/albums?limit=${limit}&offset=${offset}`),
    api.get<MetadataAlbumSummary[]>(`/api/albums?limit=${limit}&offset=${offset}`),
  ]);
  if (metadataResult.status === "fulfilled" && metadataResult.value.length) {
    return albumSummaries(metadataResult.value, localResult.status === "fulfilled" ? localResult.value : []);
  }
  if (localResult.status === "fulfilled") return localResult.value;
  if (metadataResult.status === "fulfilled") return [];
  throw localResult.reason;
}

async function hydrateMetadataTracks(references: MetadataTrackReference[]): Promise<Track[]> {
  const ids = references.map(({ id }) => id);
  if (!ids.length) return [];
  const batches: string[][] = [];
  for (let index = 0; index < ids.length; index += 100) batches.push(ids.slice(index, index + 100));
  const pages = await Promise.all(batches.map((batch) => api.get<Track[]>(tracksUrl({ ids: batch }))));
  const tracksById = new Map(pages.flat().map((track) => [track.id, track]));
  return ids.flatMap((id) => {
    const track = tracksById.get(id);
    return track ? [track] : [];
  });
}

function formatTime(seconds: number) {
  const safe = Math.max(0, Math.floor(Number.isFinite(seconds) ? seconds : 0));
  return Math.floor(safe / 60) + ":" + String(safe % 60).padStart(2, "0");
}

function homePersonalizationMessage(feed: HomeFeed): string {
  if (feed.profileStatus === "BUILDING") return "Estamos preparando novas recomendações.";
  if (!feed.learningEnabled) return "Aprendizado com seus hábitos desativado.";
  if (feed.profileStatus === "COLD_START") return "Ouça algumas faixas para formar suas recomendações.";
  if (feed.profileStatus === "FAILED") return "As recomendações disponíveis continuam acessíveis.";
  return feed.personalized ? "Sugestões personalizadas para você." : "Sugestões baseadas no seu acervo.";
}

function formatDateTime(value: string | null | undefined): string | null {
  if (!value) return null;
  const date = new Date(value);
  if (Number.isNaN(date.getTime())) return null;
  return new Intl.DateTimeFormat("pt-BR", { dateStyle: "medium", timeStyle: "short" }).format(date);
}

function cleanRecommendationText(value: string | null | undefined): string {
  return (value ?? "").replace(/\bSMART\b/giu, "").replace(/\s{2,}/gu, " ").replace(/\s+([,.])/gu, "$1").trim();
}

function dateTime(timestamp: number) {
  return new Intl.DateTimeFormat("pt-BR", { dateStyle: "medium", timeStyle: "short" }).format(new Date(timestamp));
}

function historyGroupLabel(timestamp: number) {
  const date = new Date(timestamp);
  const today = new Date();
  today.setHours(0, 0, 0, 0);
  const yesterday = new Date(today);
  yesterday.setDate(yesterday.getDate() - 1);
  const value = new Date(date);
  value.setHours(0, 0, 0, 0);
  if (value.getTime() === today.getTime()) return "Hoje";
  if (value.getTime() === yesterday.getTime()) return "Ontem";
  return new Intl.DateTimeFormat("pt-BR", { dateStyle: "long" }).format(date);
}

function Login({ onLogin }: { onLogin: (user: User) => void }) {
  const [username, setUsername] = useState("");
  const [password, setPassword] = useState("");
  const [busy, setBusy] = useState(false);
  const submit = async (event: FormEvent) => {
    event.preventDefault();
    setBusy(true);
    try { onLogin(await api.post<User>("/api/auth/login", { username, password })); }
    catch (reason) { toast.error(reason instanceof ApiError && reason.status === 401 ? "Usuário ou senha inválidos." : errorForUser(reason, "Não foi possível entrar. Tente novamente.")); }
    finally { setBusy(false); }
  };
  return (
    <main className="auth-shell">
      <form className="auth-card" onSubmit={submit}>
        <div className="auth-brand"><img src="/latentjam-logo.svg" width="44" height="44" alt="" /><span>LatentJam</span></div>
        <p className="section-kicker">MÚSICA, EM OUTRA CAMADA</p>
        <h1>Seu som começa aqui.</h1>
        <p className="auth-description">Entre para acessar a biblioteca da família.</p>
        <label htmlFor="login-username">Usuário</label>
        <input id="login-username" name="username" autoComplete="username" spellCheck={false} value={username} onChange={(event) => setUsername(event.target.value)} required />
        <label htmlFor="login-password">Senha</label>
        <input id="login-password" name="password" type="password" autoComplete="current-password" value={password} onChange={(event) => setPassword(event.target.value)} required />
        <Button variant="primary" type="submit" disabled={busy}>{busy ? "Entrando…" : "Entrar"}</Button>
      </form>
    </main>
  );
}

function ChangePassword({ onDone, onCancel }: { onDone: () => void; onCancel?: () => void }) {
  const [oldPassword, setOldPassword] = useState("");
  const [newPassword, setNewPassword] = useState("");
  const [busy, setBusy] = useState(false);
  const submit = async (event: FormEvent) => {
    event.preventDefault();
    setBusy(true);
    try {
      await api.post<void>("/api/auth/change-password", { currentPassword: oldPassword, newPassword });
      toast.success("Senha alterada");
      onDone();
    } catch (reason) { toast.error(errorForUser(reason, "Não foi possível alterar a senha. Confira a senha atual e tente novamente.")); }
    finally { setBusy(false); }
  };
  return (
    <form className="password-form settings-panel" onSubmit={submit}>
      <label htmlFor="current-password">Senha atual</label>
      <input id="current-password" name="current-password" type="password" autoComplete="current-password" value={oldPassword} onChange={(event) => setOldPassword(event.target.value)} required />
      <label htmlFor="new-password">Nova senha</label>
      <input id="new-password" name="new-password" type="password" autoComplete="new-password" minLength={12} value={newPassword} onChange={(event) => setNewPassword(event.target.value)} required />
      <p className="form-hint">Use pelo menos 12 caracteres.</p>
      <div className="form-actions">
        {onCancel && <Button type="button" variant="ghost" onClick={onCancel}>Cancelar</Button>}
        <Button variant="primary" type="submit" disabled={busy}>{busy ? "Salvando…" : "Salvar senha"}</Button>
      </div>
    </form>
  );
}

function AppNavigationLink({
  page,
  label,
  icon,
  active,
  onNavigate,
  mobile = false,
}: {
  page: Page;
  label: string;
  icon: IconName;
  active: boolean;
  onNavigate: (page: Page) => void;
  mobile?: boolean;
}) {
  const className = (mobile ? "bottom-nav-link" : "sidebar-link") + (active ? " is-active" : "");
  const [compactRail, setCompactRail] = useState(() => !mobile && window.matchMedia("(min-width: 640px) and (max-width: 1099px)").matches);
  useEffect(() => {
    if (mobile) return;
    const media = window.matchMedia("(min-width: 640px) and (max-width: 1099px)");
    const update = () => setCompactRail(media.matches);
    media.addEventListener("change", update);
    return () => media.removeEventListener("change", update);
  }, [mobile]);
  const link = (
    <a
      href={"#/" + page}
      className={className}
      aria-label={label}
      aria-current={active ? "page" : undefined}
      onClick={(event) => {
        if (event.button !== 0 || event.metaKey || event.ctrlKey || event.shiftKey || event.altKey) return;
        event.preventDefault();
        onNavigate(page);
      }}
    >
      <Icon name={icon} size={19} />
      <span>{label}</span>
    </a>
  );
  if (!compactRail) return link;
  return <Tooltip><TooltipTrigger asChild>{link}</TooltipTrigger><TooltipContent side="right">{label}</TooltipContent></Tooltip>;
}

function ProfileMenu({ user, navigate, onLogout }: { user: User; navigate: (page: Page) => void; onLogout: () => void }) {
  const initials = user.username.slice(0, 2).toLocaleUpperCase("pt-BR");
  return (
    <DropdownMenu>
      <Tooltip>
        <TooltipTrigger asChild>
          <DropdownMenuTrigger asChild>
            <button className="profile-trigger" aria-label={"Conta de " + user.username}>
              <span className="profile-avatar">{initials}</span>
            </button>
          </DropdownMenuTrigger>
        </TooltipTrigger>
        <TooltipContent side="bottom">Conta de {user.username}</TooltipContent>
      </Tooltip>
      <DropdownMenuContent align="end" className="profile-menu">
        <DropdownMenuLabel className="profile-menu-label">
          <span className="profile-menu-name">{user.username}</span>
          <span className="profile-menu-role">{user.role === "OWNER" ? "Owner da biblioteca" : "Membro da família"}</span>
        </DropdownMenuLabel>
        <DropdownMenuSeparator />
        <DropdownMenuItem onSelect={() => navigate("settings")}><SettingsIcon size={17} aria-hidden="true" /> Configurações</DropdownMenuItem>
        {user.role === "OWNER" && <DropdownMenuItem onSelect={() => navigate("admin")}><UsersRoundIcon size={17} aria-hidden="true" /> Administração</DropdownMenuItem>}
        <DropdownMenuItem onSelect={() => navigate("password")}><HeartIcon size={17} aria-hidden="true" /> Alterar senha</DropdownMenuItem>
        <DropdownMenuSeparator />
        <DropdownMenuItem destructive onSelect={onLogout}><LogoutIcon size={17} aria-hidden="true" /> Sair</DropdownMenuItem>
      </DropdownMenuContent>
    </DropdownMenu>
  );
}

function Sidebar({
  page,
  playlists,
  navigate,
  onPlayPlaylist,
}: {
  page: Page;
  playlists: Playlist[];
  navigate: (page: Page) => void;
  onPlayPlaylist: (playlist: Playlist) => void;
}) {
  return (
    <aside className="sidebar">
      <ScrollArea className="sidebar-scroll-area" viewportClassName="sidebar-scroll-viewport" viewportProps={{ role: "region", tabIndex: 0, "aria-label": "Navegação e playlists" }}>
        <div className="sidebar-scroll-content">
          <a className="brand-lockup" href="#/home" onClick={(event) => { event.preventDefault(); navigate("home"); }}>
            <img src="/latentjam-logo.svg" width="36" height="36" alt="" />
            <span>LatentJam</span>
          </a>
          <nav className="sidebar-navigation" aria-label="Navegação principal">
            {desktopNavigation.map((item) => <AppNavigationLink key={item.page} {...item} active={page === item.page || (page === "mix" && item.page === "home")} onNavigate={navigate} />)}
          </nav>
          <section className="sidebar-playlists" aria-labelledby="sidebar-playlists-title">
            <div className="sidebar-section-title"><h2 id="sidebar-playlists-title">Suas playlists</h2><span>{playlists.length}</span></div>
            {playlists.slice(0, 6).map((playlist) => (
              <button className="sidebar-playlist-link" key={playlist.id} onClick={() => onPlayPlaylist(playlist)} aria-label={playlist.tracks.length ? "Tocar playlist " + playlist.name : "Abrir playlist " + playlist.name}>
                <Artwork track={playlist.tracks[0]} mode="playlist" alt="" size={36} />
                <span>{playlist.name}</span>
              </button>
            ))}
            {!playlists.length && <button className="sidebar-create-playlist" onClick={() => navigate("playlists")}>Criar uma playlist</button>}
            {playlists.length > 6 && <button className="sidebar-create-playlist" onClick={() => navigate("playlists")}>Ver todas</button>}
          </section>
        </div>
      </ScrollArea>
    </aside>
  );
}

function HeaderBar({ user, page, searchInput, onSearch, navigate, onLogout }: {
  user: User; page: Page; searchInput: string; onSearch: (value: string) => void; navigate: (page: Page) => void; onLogout: () => void;
}) {
  return (
    <header className="app-bar glass-surface">
      <a className="mobile-brand" href="#/home" onClick={(event) => { event.preventDefault(); navigate("home"); }}>
        <img src="/latentjam-logo.svg" width="32" height="32" alt="" /><span>LatentJam</span>
      </a>
      <div className="app-bar-context"><span>LatentJam</span><span aria-hidden="true">/</span><span>{pageLabels[page]}</span></div>
      <label className="global-search" htmlFor="global-search-input">
        <SearchIcon size={18} aria-hidden="true" />
        <input id="global-search-input" name="global-search" type="search" placeholder="Pesquisar músicas, artistas ou álbuns…" autoComplete="off" value={searchInput} onChange={(event) => onSearch(event.target.value)} />
      </label>
      <div className="app-bar-actions">
        {page !== "search" && <IconTooltipButton label="Pesquisar" className="icon-button mobile-search-button" onClick={() => navigate("search")}><SearchIcon size={19} aria-hidden="true" /></IconTooltipButton>}
        <ProfileMenu user={user} navigate={navigate} onLogout={onLogout} />
      </div>
    </header>
  );
}

function LoadingRows() {
  return <div className="loading-rows" aria-label="Carregando" role="status">{[0, 1, 2, 3].map((item) => <div className="loading-row" key={item}><span /><div><i /><i /></div></div>)}</div>;
}

function ErrorState({ message, onRetry }: { message: string; onRetry: () => void }) {
  return <EmptyState title="Não foi possível carregar esta página" description={message} icon={<XIcon size={22} />} action={<Button onClick={onRetry}>Tentar novamente</Button>} />;
}

function LibraryPage({ navigate }: { navigate: (page: Page) => void }) {
  const sections: { page: Page; icon: IconName; title: string; description: string }[] = [
    { page: "tracks", icon: "music", title: "Músicas", description: "Todas as faixas disponíveis no acervo" },
    { page: "artists", icon: "artists", title: "Artistas", description: "Pessoas por trás da música" },
    { page: "albums", icon: "albums", title: "Álbuns", description: "Capas e coleções completas" },
    { page: "favorites", icon: "favorites", title: "Favoritos", description: "Faixas que você marcou" },
    { page: "playlists", icon: "playlists", title: "Playlists", description: "Coleções que você organizou" },
    { page: "history", icon: "history", title: "Histórico", description: "O que você ouviu recentemente" },
  ];
  return (
    <div className="library-links" role="list">
      {sections.map(({ page, icon, title, description }) => (
        <button className="library-link" key={page} role="listitem" onClick={() => navigate(page)}>
          <span className="library-link-icon"><Icon name={icon} size={20} /></span>
          <span className="library-link-copy"><strong>{title}</strong><small>{description}</small></span>
          <ArrowRightIcon size={18} aria-hidden="true" />
        </button>
      ))}
    </div>
  );
}

function LoginOrFirstRun() {
  const [user, setUser] = useState<User | null>(null);
  const [checked, setChecked] = useState(false);
  useEffect(() => { void api.get<User>("/api/auth/me").then(setUser).catch(() => setUser(null)).finally(() => setChecked(true)); }, []);
  if (!checked) return <div className="boot-screen"><img src="/latentjam-logo.svg" width="44" height="44" alt="LatentJam" /><span>Preparando sua biblioteca…</span></div>;
  if (!user) return <Login onLogin={setUser} />;
  if (user.passwordChangeRequired) return <main className="auth-shell"><div className="auth-card"><div className="auth-brand"><img src="/latentjam-logo.svg" width="44" height="44" alt="" /><span>LatentJam</span></div><p className="section-kicker">PRIMEIRO ACESSO</p><h1>Defina sua senha</h1><p className="auth-description">Substitua a senha temporária para continuar.</p><ChangePassword onDone={() => { void api.get<User>("/api/auth/me").then(setUser).catch(() => setUser(null)); }} /></div></main>;
  return <AuthenticatedApp user={user} onUserChange={setUser} />;
}

function AuthenticatedApp({ user, onUserChange }: { user: User; onUserChange: (user: User | null) => void }) {
  const player = usePlayer();
  const [page, setPage] = useState<Page>(() => routeFromLocation().page);
  const [mixId, setMixId] = useState<string | null>(() => routeFromLocation().mixId);
  const [searchInput, setSearchInput] = useState(() => routeFromLocation().query);
  const [searchQuery, setSearchQuery] = useState(() => routeFromLocation().query);
  const [tracks, setTracks] = useState<Track[]>([]);
  const [favorites, setFavorites] = useState<Track[]>([]);
  const [artists, setArtists] = useState<Artist[]>([]);
  const [albums, setAlbums] = useState<Album[]>([]);
  const [homeFeed, setHomeFeed] = useState<HomeFeed | null>(null);
  const [homeTracksError, setHomeTracksError] = useState(false);
  const [homePlaylistsError, setHomePlaylistsError] = useState(false);
  const [mixDetails, setMixDetails] = useState<RecommendationMix | null>(null);
  const [savedMixIds, setSavedMixIds] = useState<Set<string>>(() => new Set());
  const [mixSaving, setMixSaving] = useState(false);
  const [refreshingHome, setRefreshingHome] = useState(false);
  const [playlists, setPlaylists] = useState<Playlist[]>([]);
  const [history, setHistory] = useState<HistoryEntry[]>([]);
  const [historyTracks, setHistoryTracks] = useState<Track[]>([]);
  const [detailTracks, setDetailTracks] = useState<Track[]>([]);
  const [detailTitle, setDetailTitle] = useState<string | null>(null);
  const [detailReturnPage, setDetailReturnPage] = useState<Page>("artists");
  const [detailArtistPage, setDetailArtistPage] = useState<ArtistTrackPage | null>(null);
  const [recommendations, setRecommendations] = useState<{ track: Track; score: number }[]>([]);
  const [loading, setLoading] = useState(false);
  const [moreLoading, setMoreLoading] = useState(false);
  const [pageError, setPageError] = useState<string | null>(null);
  const [retryToken, setRetryToken] = useState(0);
  const [trackOffset, setTrackOffset] = useState(0);
  const [artistOffset, setArtistOffset] = useState(0);
  const [albumOffset, setAlbumOffset] = useState(0);
  const [editor, setEditor] = useState<Playlist | null | undefined>(undefined);
  const [deleteCandidate, setDeleteCandidate] = useState<Playlist | null>(null);
  const [trackToPlaylist, setTrackToPlaylist] = useState<Track | null>(null);

  const byId = useMemo(() => new Map([...tracks, ...favorites, ...historyTracks, ...detailTracks].map((track) => [track.id, track])), [tracks, favorites, historyTracks, detailTracks]);

  const refreshPlaylists = useCallback(async () => {
    const next = await api.get<Playlist[]>("/api/playlists");
    setPlaylists(next);
  }, []);

  useEffect(() => { void api.get<Preferences>("/api/preferences").then(player.updatePreferences).catch(() => undefined); }, [player.updatePreferences]);
  useEffect(() => {
    if (!player.error) return;
    if (player.error.startsWith("Convertendo")) toast.message(player.error, { id: "player-feedback", duration: 6000 });
    else toast.error(player.error, { id: "player-feedback" });
  }, [player.error]);
  useEffect(() => {
    const syncLocation = () => {
      const route = routeFromLocation();
      setPage(route.page);
      setMixId(route.mixId);
      setSearchInput(route.query);
      setSearchQuery(route.query);
      setDetailTitle(null);
      setDetailArtistPage(null);
      setMixDetails(null);
    };
    window.addEventListener("popstate", syncLocation);
    window.addEventListener("hashchange", syncLocation);
    return () => { window.removeEventListener("popstate", syncLocation); window.removeEventListener("hashchange", syncLocation); };
  }, []);
  useEffect(() => {
    const timer = window.setTimeout(() => {
      const next = searchInput.trim();
      setSearchQuery(next);
      if (page === "search") writeRoute("search", next, true);
    }, 220);
    return () => window.clearTimeout(timer);
  }, [searchInput, page]);

  const navigate = useCallback((nextPage: Page) => {
    setPage(nextPage);
    setDetailTitle(null);
    setDetailTracks([]);
    setDetailArtistPage(null);
    setMixId(null);
    setMixDetails(null);
    setPageError(null);
    if (nextPage !== "search") {
      setSearchInput("");
      setSearchQuery("");
    }
    writeRoute(nextPage, nextPage === "search" ? searchInput.trim() : "");
  }, [searchInput]);

  const hydrateHistory = async (entries: HistoryEntry[]) => {
    const ids = [...new Set(entries.map((entry) => entry.trackId))].slice(0, 500);
    return ids.length ? api.get<Track[]>(tracksUrl({ ids })) : [];
  };

  useEffect(() => {
    let active = true;
    setLoading(true);
    setPageError(null);

    const load = async () => {
      try {
        if (page === "home") {
          setHomeTracksError(false);
          setHomePlaylistsError(false);
          const [feedResult, playlistResult, tracksResult] = await Promise.allSettled([
            api.get<HomeFeed>("/api/home"),
            api.get<Playlist[]>("/api/playlists"),
            api.get<Track[]>(tracksUrl({ limit: 12, offset: 0 })),
          ]);
          if (feedResult.status === "rejected") throw feedResult.reason;
          if (!active) return;
          setHomeFeed(feedResult.value);
          setPlaylists(playlistResult.status === "fulfilled" ? playlistResult.value : []);
          setTracks(tracksResult.status === "fulfilled" ? tracksResult.value : []);
          setHomePlaylistsError(playlistResult.status === "rejected");
          setHomeTracksError(tracksResult.status === "rejected");
        } else if (page === "mix" && mixId) {
          const result = await api.get<RecommendationMix>(`/api/recommendations/mixes/${encodeURIComponent(mixId)}`);
          if (active) setMixDetails(result);
        } else if (page === "search" || page === "tracks") {
          const result = await api.get<Track[]>(tracksUrl({ limit: 300, offset: 0, query: page === "search" ? searchQuery : "" }));
          if (active) { setTracks(result); setTrackOffset(result.length); }
        } else if (page === "artists") {
          const result = await loadArtistSummaries(60, 0);
          if (active) { setArtists(result); setArtistOffset(result.length); }
        } else if (page === "albums") {
          const result = await loadAlbumSummaries(60, 0);
          if (active) { setAlbums(result); setAlbumOffset(result.length); }
        } else if (page === "favorites") {
          const result = await api.get<Track[]>("/api/favorites?limit=300&offset=0");
          if (active) { setFavorites(result); setTrackOffset(result.length); }
        } else if (page === "playlists") {
          await refreshPlaylists();
        } else if (page === "history") {
          const entries = await api.get<HistoryEntry[]>("/api/history?limit=300");
          const records = await hydrateHistory(entries);
          if (active) { setHistory(entries); setHistoryTracks(records); }
        }
      } catch (reason) {
        if (active) setPageError(errorForUser(reason,
          page === "albums" ? "Os álbuns não puderam ser carregados. Tente novamente."
            : page === "mix" ? "Este mix não pôde ser carregado. Tente novamente."
              : page === "home" ? "As recomendações não puderam ser carregadas. Tente novamente."
                : "Os dados desta seção não puderam ser carregados. Tente novamente."));
      } finally {
        if (active) setLoading(false);
      }
    };

    void load();
    return () => { active = false; };
  }, [page, mixId, searchQuery, retryToken, refreshPlaylists]);

  useEffect(() => {
    if (page !== "home" || homeFeed?.profileStatus !== "BUILDING") return;
    let active = true;
    let timer: number | undefined;
    let loggedPollError = false;
    const pollHome = async () => {
      try {
        const feed = await api.get<HomeFeed>("/api/home");
        if (!active) return;
        loggedPollError = false;
        setHomeFeed(feed);
        if (feed.profileStatus === "BUILDING") timer = window.setTimeout(() => { void pollHome(); }, 5000);
      } catch (reason) {
        if (!active) return;
        if (!loggedPollError) {
          console.error("Não foi possível verificar o estado das recomendações.", reason);
          loggedPollError = true;
        }
        timer = window.setTimeout(() => { void pollHome(); }, 5000);
      }
    };
    timer = window.setTimeout(() => { void pollHome(); }, 5000);
    return () => {
      active = false;
      if (timer !== undefined) window.clearTimeout(timer);
    };
  }, [page, homeFeed?.profileStatus]);

  const playTracks = useCallback((items: Track[], index: number, surface = "COLLECTION") => player.playList(items, index, surface), [player]);

  const openMix = (id: string) => {
    setPage("mix");
    setMixId(id);
    setMixDetails(null);
    setDetailTitle(null);
    setDetailTracks([]);
    setPageError(null);
    setSearchInput("");
    setSearchQuery("");
    writeRoute("mix", "", false, id);
  };

  const refreshRecommendations = async () => {
    if (refreshingHome) return;
    setRefreshingHome(true);
    try {
      if (homeFeed?.profileStatus === "BUILDING") {
        const feed = await api.get<HomeFeed>("/api/home");
        setHomeFeed(feed);
        if (feed.profileStatus === "BUILDING") toast.message("A atualização ainda está em andamento.");
        else toast.success("Recomendações atualizadas");
        return;
      }
      const result = await api.post<RecommendationRefreshResult>("/api/recommendations/refresh");
      const feed = await api.get<HomeFeed>("/api/home");
      setHomeFeed({ ...feed, profileStatus: result.profileStatus });
      if (result.status === "BUILDING") {
        toast.message("Atualização solicitada", { description: "As recomendações serão preparadas em segundo plano." });
      } else {
        toast.success("Recomendações atualizadas");
      }
    } catch (reason) {
      toast.error(errorForUser(reason, "Não foi possível atualizar as recomendações."));
    } finally {
      setRefreshingHome(false);
    }
  };

  const saveRecommendationMix = async () => {
    if (!mixDetails || mixSaving) return;
    setMixSaving(true);
    try {
      const result = await api.post<Playlist | { playlist: Playlist }>(`/api/recommendations/mixes/${encodeURIComponent(mixDetails.id)}/save`);
      const saved = "playlist" in result ? result.playlist : result;
      setPlaylists((current) => [saved, ...current.filter((playlist) => playlist.id !== saved.id)]);
      setSavedMixIds((current) => new Set(current).add(mixDetails.id));
      toast.success("Mix salvo nas playlists", { description: saved.name });
    } catch (reason) {
      toast.error(errorForUser(reason, "Não foi possível salvar este mix."));
    } finally {
      setMixSaving(false);
    }
  };
  const playMixRandomly = () => {
    if (!mixDetails?.tracks.length) return;
    const shuffled = [...mixDetails.tracks];
    for (let index = shuffled.length - 1; index > 0; index--) {
      const swapIndex = Math.floor(Math.random() * (index + 1));
      [shuffled[index], shuffled[swapIndex]] = [shuffled[swapIndex]!, shuffled[index]!];
    }
    player.setShuffle(true);
    player.playList(shuffled, 0, "FOR_YOU");
  };
  const enqueueRecommendationMix = () => {
    if (!mixDetails?.tracks.length) return;
    const queuedIds = new Set([player.current?.track.id, ...player.queue.map((entry) => entry.track.id)]);
    const addedCount = mixDetails.tracks.filter((track) => !queuedIds.has(track.id)).length;
    player.enqueue(mixDetails.tracks);
    if (addedCount) toast.success(`${addedCount} ${addedCount === 1 ? "faixa adicionada" : "faixas adicionadas"} à fila`);
    else toast.message("As faixas deste mix já estão na fila.");
  };
  const updateFavorite = async (track: Track): Promise<boolean> => {
    const favorite = !track.favorite;
    try {
      await api.post("/api/tracks/" + encodeURIComponent(track.id) + "/favorite", { favorite });
      const update = (items: Track[]) => items.map((item) => item.id === track.id ? { ...item, favorite } : item);
      setTracks(update);
      setFavorites((items) => favorite ? [{ ...track, favorite }, ...items.filter((item) => item.id !== track.id)] : items.filter((item) => item.id !== track.id));
      setHistoryTracks(update);
      setPlaylists((items) => items.map((playlist) => ({ ...playlist, tracks: update(playlist.tracks) })));
      setHomeFeed((current) => current ? { ...current, sections: current.sections.map((section) => ({
        ...section,
        items: section.items.map((item) => item.track?.id === track.id ? { ...item, track: { ...item.track, favorite } } : item),
      })) } : current);
      setMixDetails((current) => current ? { ...current, tracks: update(current.tracks) } : current);
      return true;
    } catch (reason) {
      toast.error(errorForUser(reason, "Não foi possível atualizar os favoritos."));
      return false;
    }
  };

  const submitRecommendationFeedback = async (trackId: string, feedback: RecommendationFeedback) => {
    try {
      await api.post<void>("/api/recommendations/feedback", { trackId, feedback });
      if (feedback === "NOT_INTERESTED") {
        setHomeFeed((current) => current ? {
          ...current,
          sections: current.sections.map((section) => ({
            ...section,
            items: section.items.filter((item) => item.track?.id !== trackId),
          })),
        } : current);
        setMixDetails((current) => current ? { ...current, tracks: current.tracks.filter((track) => track.id !== trackId) } : current);
      }
      toast.success(feedback === "LIKE" ? "Preferência registrada" : "Recomendações ajustadas");
    } catch (reason) {
      toast.error(errorForUser(reason, "Não foi possível registrar sua preferência."));
    }
  };

  const rows = (items: Track[], surface = "COLLECTION", compact = false, recommendationFeedback = false) => (
    <div className="track-list" role="list">
      {items.map((track, index) => <TrackRow
        key={track.id + ":" + index}
        track={track}
        active={player.current?.track.id === track.id}
        compact={compact}
        onPlay={() => playTracks(items, index, surface)}
        onFavorite={() => void updateFavorite(track)}
        onSimilar={() => void findSimilar(track)}
        onRecommendationFeedback={recommendationFeedback ? (feedback) => void submitRecommendationFeedback(track.id, feedback) : undefined}
        onEnqueue={() => player.enqueue([track])}
        onAddToPlaylist={() => requestAddToPlaylist(track)}
      />)}
    </div>
  );

  const findSimilar = async (track: Track) => {
    try {
      const result = await api.get<{ track: Track; score: number }[]>("/api/tracks/" + encodeURIComponent(track.id) + "/similar");
      setRecommendations(result);
      navigate("home");
      if (!result.length) toast.message("Não há faixas parecidas disponíveis para esta música.");
    } catch (reason) { toast.error(errorForUser(reason, "Não foi possível buscar faixas parecidas.")); }
  };

  const openArtist = async (artist: Artist) => {
    try {
      if (artist.id) {
        const references = await api.get<MetadataTrackReference[]>(`/api/artists/${encodeURIComponent(artist.id)}/tracks?limit=200&offset=0`);
        const result = await hydrateMetadataTracks(references);
        setDetailArtistPage(references.length === 200 ? { artistId: artist.id, nextOffset: references.length } : null);
        setDetailReturnPage("artists"); setDetailTitle(artist.name); setDetailTracks(result); setPage("tracks"); setPageError(null); writeRoute("tracks");
      } else {
        const result = await api.get<Track[]>("/api/library/artists/" + encodeURIComponent(artist.name));
        setDetailArtistPage(null);
        setDetailReturnPage("artists"); setDetailTitle(artist.name); setDetailTracks(result); setPage("tracks"); setPageError(null); writeRoute("tracks");
      }
    } catch (reason) { toast.error(errorForUser(reason, "Não foi possível abrir este artista.")); }
  };

  const openAlbum = async (album: Album) => {
    try {
      const result = album.id
        ? await hydrateMetadataTracks(await api.get<MetadataTrackReference[]>(`/api/albums/${encodeURIComponent(album.id)}/tracks`))
        : await api.get<Track[]>("/api/library/albums/" + encodeURIComponent(album.name) + (album.artist ? "?artist=" + encodeURIComponent(album.artist) : ""));
      setDetailArtistPage(null);
      setDetailReturnPage("albums"); setDetailTitle(album.name); setDetailTracks(result); setPage("tracks"); setPageError(null); writeRoute("tracks");
    } catch (reason) { toast.error(errorForUser(reason, "Não foi possível abrir este álbum. Tente novamente.")); }
  };

  const loadMoreArtistTracks = async () => {
    if (!detailArtistPage || moreLoading) return;
    setMoreLoading(true);
    try {
      const page = detailArtistPage;
      const references = await api.get<MetadataTrackReference[]>(`/api/artists/${encodeURIComponent(page.artistId)}/tracks?limit=200&offset=${page.nextOffset}`);
      const result = await hydrateMetadataTracks(references);
      setDetailTracks((current) => [...current, ...result]);
      setDetailArtistPage(references.length === 200 ? { artistId: page.artistId, nextOffset: page.nextOffset + references.length } : null);
    } catch (reason) { toast.error(errorForUser(reason, "Não foi possível carregar mais faixas.")); }
    finally { setMoreLoading(false); }
  };

  const loadMoreTracks = async () => {
    if (moreLoading) return;
    setMoreLoading(true);
    try {
      const result = page === "favorites"
        ? await api.get<Track[]>(`/api/favorites?limit=300&offset=${trackOffset}`)
        : await api.get<Track[]>(tracksUrl({ limit: 300, offset: trackOffset, query: page === "search" ? searchQuery : "" }));
      if (page === "favorites") setFavorites((current) => [...current, ...result]);
      else setTracks((current) => [...current, ...result]);
      setTrackOffset((current) => current + result.length);
    } catch (reason) { toast.error(errorForUser(reason, "Não foi possível carregar mais músicas.")); }
    finally { setMoreLoading(false); }
  };

  const loadMoreArtists = async () => {
    setMoreLoading(true);
    try {
      const result = await loadArtistSummaries(60, artistOffset);
      setArtists((current) => [...current, ...result]); setArtistOffset((current) => current + result.length);
    } catch (reason) { toast.error(errorForUser(reason, "Não foi possível carregar mais artistas.")); }
    finally { setMoreLoading(false); }
  };

  const loadMoreAlbums = async () => {
    setMoreLoading(true);
    try {
      const result = await loadAlbumSummaries(60, albumOffset);
      setAlbums((current) => [...current, ...result]); setAlbumOffset((current) => current + result.length);
    } catch (reason) { toast.error(errorForUser(reason, "Não foi possível carregar mais álbuns.")); }
    finally { setMoreLoading(false); }
  };

  const requestAddToPlaylist = (track: Track) => {
    if (!playlists.length) {
      toast.message("Crie uma playlist antes de adicionar esta faixa.");
      navigate("playlists");
      setEditor(null);
      return;
    }
    setTrackToPlaylist(track);
  };

  const addTrackToPlaylist = async (playlist: Playlist) => {
    if (!trackToPlaylist) return;
    if (playlist.tracks.some((track) => track.id === trackToPlaylist.id)) {
      toast.message("Esta faixa já está na playlist.");
      setTrackToPlaylist(null);
      return;
    }
    try {
      await api.put("/api/playlists/" + encodeURIComponent(playlist.id), {
        name: playlist.name,
        keepInSmart: playlist.keepInSmart,
        trackIds: [...playlist.tracks.map((track) => track.id), trackToPlaylist.id],
      });
      await refreshPlaylists();
      toast.success("Faixa adicionada à playlist", { description: playlist.name });
      setTrackToPlaylist(null);
    } catch (reason) { toast.error(errorForUser(reason, "Não foi possível adicionar a faixa à playlist.")); }
  };

  const deletePlaylist = async () => {
    if (!deleteCandidate) return;
    try {
      await api.delete("/api/playlists/" + encodeURIComponent(deleteCandidate.id));
      await refreshPlaylists();
      toast.success("Playlist removida", { description: deleteCandidate.name });
      setDeleteCandidate(null);
    } catch (reason) { toast.error(errorForUser(reason, "Não foi possível excluir a playlist.")); }
  };

  const onLogout = async () => {
    player.stopPlayback();
    await api.post<void>("/api/auth/logout").catch(() => undefined);
    onUserChange(null);
  };

  const updateAuthenticatedUser = async () => {
    try {
      const refreshed = await api.get<User>("/api/auth/me");
      onUserChange(refreshed);
      navigate("settings");
    } catch (reason) { toast.error(errorForUser(reason, "A senha mudou, mas não foi possível atualizar a sessão.")); }
  };

  const loadPreferences = async (next: Preferences) => {
    const previous = player.preferences;
    try { await player.savePreferences(next); toast.success("Preferência salva"); }
    catch (reason) { player.updatePreferences(previous); toast.error(errorForUser(reason, "Não foi possível salvar esta preferência.")); }
  };

  const handleSearch = (value: string) => {
    setSearchInput(value);
    if (page !== "search") {
      setPage("search"); setMixId(null); setMixDetails(null); setPageError(null); setDetailTitle(null); setDetailTracks([]);
      writeRoute("search", value.trim());
    }
  };

  const handleTrackPlay = (items: Track[], index: number, surface = "COLLECTION") => playTracks(items, index, surface);
  const mixSaved = !!mixDetails && savedMixIds.has(mixDetails.id);
  const pageTitle = page === "tracks" && detailTitle ? detailTitle : page === "mix" && mixDetails ? cleanRecommendationText(mixDetails.title) || pageLabels.mix : pageLabels[page];
  const pageDescription: Partial<Record<Page, string>> = {
    home: "Música do seu acervo, guiada pelo som.",
    search: "Encontre músicas, artistas e álbuns no seu acervo.",
    tracks: "Todas as faixas disponíveis na biblioteca.",
    mix: "Uma seleção para continuar ouvindo.",
    artists: "Artistas presentes na sua biblioteca.",
    albums: "Álbuns presentes na sua biblioteca.",
    favorites: "As faixas que você guardou para ouvir de novo.",
    playlists: "Organize suas faixas em coleções próprias.",
    history: "Sua reprodução recente, agrupada por dia.",
    library: "Músicas, artistas, álbuns e coleções em um só lugar.",
    settings: "Ajuste a aparência, a reprodução e sua conta.",
    admin: "Gerencie a biblioteca compartilhada e os membros.",
    password: "Atualize sua senha de acesso.",
  };

  let content: ReactNode;
  if (pageError) content = <ErrorState message={pageError} onRetry={() => setRetryToken((token) => token + 1)} />;
  else if (page === "library") content = <LibraryPage navigate={navigate} />;
  else if (page === "home") content = loading ? <LoadingRows /> : (
    <div className="home-content">
      {homeFeed && <p className="home-feed-status" role="status">{homePersonalizationMessage(homeFeed)}</p>}
      {homeFeed?.sections.map((section) => <RecommendationSection
        key={section.id}
        section={section}
        activeTrackId={player.current?.track.id}
        onPlayTracks={handleTrackPlay}
        onFavorite={(track) => { void updateFavorite(track); }}
        onSimilar={(track) => { void findSimilar(track); }}
        onEnqueue={(track) => player.enqueue([track])}
        onAddToPlaylist={requestAddToPlaylist}
        onFeedback={(trackId, feedback) => { void submitRecommendationFeedback(trackId, feedback); }}
        onOpenMix={openMix}
        onOpenArtist={(artist) => { void openArtist(artist); }}
        onOpenAlbum={(album) => { void openAlbum(album); }}
      />)}
      {homeTracksError && <ErrorState message="As músicas da biblioteca não puderam ser carregadas." onRetry={() => setRetryToken((token) => token + 1)} />}
      {!homeTracksError && tracks.length > 0 && <section className="home-section">
        <SectionHeading title="Músicas da biblioteca" action={<Button variant="ghost" onClick={() => navigate("tracks")}>Todas as músicas <ArrowRightIcon size={16} className="button-icon" aria-hidden="true" /></Button>} />
        {rows(tracks.slice(0, 5), "FOR_YOU", true)}
      </section>}
      {homePlaylistsError && <ErrorState message="As playlists não puderam ser carregadas." onRetry={() => setRetryToken((token) => token + 1)} />}
      {!homePlaylistsError && playlists.length > 0 && <section className="home-section">
        <SectionHeading title="Suas playlists" action={<Button variant="ghost" onClick={() => navigate("playlists")}>Ver playlists <ArrowRightIcon size={16} className="button-icon" aria-hidden="true" /></Button>} />
        <div className="horizontal-collection-row">{playlists.slice(0, 6).map((playlist) => <button className="home-playlist-tile" key={playlist.id} onClick={() => playlist.tracks.length ? player.playList(playlist.tracks, 0) : navigate("playlists")}>
          <Artwork track={playlist.tracks[0]} mode="playlist" alt="" size={180} />
          <strong>{playlist.name}</strong><span>{playlist.tracks.length} {playlist.tracks.length === 1 ? "faixa" : "faixas"}</span>
        </button>)}</div>
      </section>}
      {recommendations.length > 0 && <section className="home-section">
        <SectionHeading title="Faixas parecidas" description="Sugestões calculadas a partir das características do áudio." action={<IconTooltipButton label="Fechar sugestões" onClick={() => setRecommendations([])}><XIcon size={17} aria-hidden="true" /></IconTooltipButton>} />
        {rows(recommendations.map((item) => item.track), "FOR_YOU", true)}
        <p className="recommendation-caption">As pontuações retornadas pelo mecanismo não são exibidas como uma classificação absoluta.</p>
      </section>}
      {!homeFeed?.sections.some((section) => section.items.length) && !tracks.length && !playlists.length && !recommendations.length && !homeTracksError && !homePlaylistsError && <EmptyState title="Sua biblioteca está pronta para começar" description={user.role === "OWNER" ? "Sincronize o acervo na Administração para ver músicas, álbuns e artistas." : "Peça ao Owner da biblioteca para sincronizar as músicas."} icon={<AudioLinesIcon size={24} />} action={user.role === "OWNER" ? <Button onClick={() => navigate("admin")}>Abrir Administração</Button> : undefined} />}
    </div>
  );
  else if (page === "mix") content = loading ? <LoadingRows /> : mixDetails ? <div className="mix-detail-layout">
    <section className="mix-detail-overview" aria-label="Detalhes da seleção">
      <Artwork className="mix-detail-artwork" artwork={mixDetails.artwork} track={mixDetails.tracks[0]} src={mixDetails.artworkUrl} mode="playlist" alt={`Capa de ${cleanRecommendationText(mixDetails.title) || "mix"}`} size={260} />
      <div className="mix-detail-copy">
        <p className="section-kicker">{mixDetails.personalized ? "FEITO PARA VOCÊ" : "DO SEU ACERVO"}</p>
        {(cleanRecommendationText(mixDetails.description) || cleanRecommendationText(mixDetails.context)) && <p>{cleanRecommendationText(mixDetails.description) || cleanRecommendationText(mixDetails.context)}</p>}
        <div className="mix-detail-meta">
          <span>{mixDetails.trackCount} {mixDetails.trackCount === 1 ? "faixa" : "faixas"}</span>
          {mixDetails.durationMs ? <span>{formatTime(mixDetails.durationMs / 1000)}</span> : null}
          {mixDetails.artistNames.length ? <span>{mixDetails.artistNames.slice(0, 3).join(", ")}</span> : null}
        </div>
        <div className="mix-detail-actions">
          <Button variant="primary" onClick={() => mixDetails.tracks.length && player.playList(mixDetails.tracks, 0, "FOR_YOU")} disabled={!mixDetails.tracks.length}><PlayIcon size={16} className="button-icon" aria-hidden="true" /> Reproduzir</Button>
          <Button variant="secondary" onClick={playMixRandomly} disabled={!mixDetails.tracks.length}><WaypointsIcon size={16} className="button-icon" aria-hidden="true" /> Tocar aleatoriamente</Button>
          <Button variant="secondary" onClick={enqueueRecommendationMix} disabled={!mixDetails.tracks.length}><AudioLinesIcon size={16} className="button-icon" aria-hidden="true" /> Adicionar à fila</Button>
          <Button variant="secondary" onClick={() => void saveRecommendationMix()} disabled={mixSaved || mixSaving || !mixDetails.tracks.length}>{mixSaving ? "Salvando…" : mixSaved ? "Salvo nas playlists" : "Salvar nas playlists"}</Button>
        </div>
        <p className="mix-detail-updated">Atualizado {formatDateTime(mixDetails.generatedAt) ?? "recentemente"}</p>
      </div>
    </section>
    {mixDetails.tracks.length ? rows(mixDetails.tracks, "FOR_YOU", true, true) : <EmptyState title="Esta seleção está sem faixas" description="Volte para as recomendações e escolha outra seleção." action={<Button variant="ghost" onClick={() => navigate("home")}>Voltar para Para você</Button>} icon={<AudioLinesIcon size={24} />} />}
  </div> : <EmptyState title="Seleção indisponível" description="Volte para Para você e escolha outra recomendação." action={<Button variant="ghost" onClick={() => navigate("home")}>Voltar para Para você</Button>} icon={<AudioLinesIcon size={24} />} />;
  else if (page === "search") content = loading ? <LoadingRows /> : searchQuery ? tracks.length ? <>{rows(tracks, "SEARCH")}{tracks.length >= 300 && <div className="load-more"><Button onClick={() => void loadMoreTracks()} disabled={moreLoading}>{moreLoading ? "Carregando…" : "Carregar mais resultados"}</Button></div>}</> : <EmptyState title="Nenhuma música encontrada" description={`Não encontramos resultados para “${searchQuery}”.`} action={<Button variant="ghost" onClick={() => { setSearchInput(""); setSearchQuery(""); }}>Limpar busca</Button>} /> : <EmptyState title="O que você quer ouvir?" description="Pesquise músicas, artistas ou álbuns que já fazem parte da biblioteca." icon={<SearchIcon size={24} />} />;
  else if (page === "tracks") {
    const visibleTracks = detailTitle ? detailTracks : tracks;
    content = loading ? <LoadingRows /> : <>
      {detailTitle && <Button variant="ghost" className="back-button" onClick={() => { setDetailTitle(null); setDetailTracks([]); navigate(detailReturnPage); }}><ArrowLeftIcon size={16} className="button-icon" aria-hidden="true" /> Voltar para {pageLabels[detailReturnPage].toLocaleLowerCase("pt-BR")}</Button>}
      {visibleTracks.length ? <>{rows(visibleTracks)}{detailArtistPage && <div className="load-more"><Button onClick={() => void loadMoreArtistTracks()} disabled={moreLoading}>{moreLoading ? "Carregando…" : "Carregar mais faixas"}</Button></div>}{!detailTitle && visibleTracks.length >= 300 && <div className="load-more"><Button onClick={() => void loadMoreTracks()} disabled={moreLoading}>{moreLoading ? "Carregando…" : "Carregar mais faixas"}</Button></div>}</> : <EmptyState title="Nenhuma faixa disponível" description="O acervo ainda não contém músicas para mostrar." icon={<AudioLinesIcon size={24} />} />}
    </>;
  }
  else if (page === "artists") content = loading ? <div className="collection-grid">{[0, 1, 2, 3, 4, 5].map((item) => <div className="collection-skeleton" key={item} />)}</div> : artists.length ? <><div className="collection-grid">{artists.map((artist) => <ArtistCard key={artist.id ?? artist.name} artist={artist} onOpen={() => void openArtist(artist)} />)}</div>{artists.length >= 60 && <div className="load-more"><Button onClick={() => void loadMoreArtists()} disabled={moreLoading}>{moreLoading ? "Carregando…" : "Carregar mais artistas"}</Button></div>}</> : <EmptyState title="Nenhum artista disponível" description="Os artistas aparecem aqui quando o acervo estiver sincronizado." icon={<UsersRoundIcon size={24} />} />;
  else if (page === "albums") content = loading ? <div className="collection-grid">{[0, 1, 2, 3, 4, 5].map((item) => <div className="collection-skeleton" key={item} />)}</div> : albums.length ? <><div className="collection-grid">{albums.map((album) => <AlbumCard key={album.id ?? album.name + album.artist} album={album} onOpen={() => void openAlbum(album)} />)}</div>{albums.length >= 60 && <div className="load-more"><Button onClick={() => void loadMoreAlbums()} disabled={moreLoading}>{moreLoading ? "Carregando…" : "Carregar mais álbuns"}</Button></div>}</> : <EmptyState title="Nenhum álbum disponível" description="Os álbuns aparecem aqui quando o acervo estiver sincronizado." icon={<Disc3Icon size={24} />} />;
  else if (page === "favorites") content = loading ? <LoadingRows /> : favorites.length ? <>{rows(favorites)}{favorites.length >= 300 && <div className="load-more"><Button onClick={() => void loadMoreTracks()} disabled={moreLoading}>{moreLoading ? "Carregando…" : "Carregar mais favoritos"}</Button></div>}</> : <EmptyState title="Seus favoritos aparecem aqui" description="Abra as ações de uma faixa para guardá-la nos favoritos." icon={<HeartIcon size={24} />} action={<Button variant="ghost" onClick={() => navigate("tracks")}>Explorar músicas</Button>} />;
  else if (page === "playlists") content = loading ? <LoadingRows /> : playlists.length ? <div className="playlist-grid">{playlists.map((playlist) => <PlaylistCard
    key={playlist.id}
    playlist={playlist}
    onPlay={() => player.playList(playlist.tracks, 0)}
    onEdit={() => setEditor(playlist)}
    onDelete={() => setDeleteCandidate(playlist)}
    onSelectTrack={(_, index) => handleTrackPlay(playlist.tracks, index)}
  />)}</div> : <EmptyState title="Crie sua primeira playlist" description="Selecione músicas do acervo e mantenha a ordem que combina com você." icon={<LayersIcon size={24} />} action={<Button variant="primary" onClick={() => setEditor(null)}><PlusIcon size={16} className="button-icon" aria-hidden="true" /> Nova playlist</Button>} />;
  else if (page === "history") {
    const groups = new Map<string, HistoryEntry[]>();
    history.forEach((entry) => { const group = historyGroupLabel(entry.startedAtMs); groups.set(group, [...(groups.get(group) ?? []), entry]); });
    content = loading ? <LoadingRows /> : history.length ? <div className="history-groups">{[...groups.entries()].map(([group, entries]) => <section className="history-group" key={group}>
      <h2>{group}</h2>
      <div className="track-list" role="list">{entries.map((entry, index) => {
        const track = byId.get(entry.trackId);
        if (!track) return <div className="track-row unavailable-row" key={entry.trackId + entry.startedAtMs + index} role="listitem" aria-label="Faixa indisponível no catálogo">
          <Artwork mode="track" alt="Capa indisponível" size={48} />
          <span className="track-main-copy"><span className="track-title">Faixa indisponível</span><span className="track-meta">Arquivo ausente do catálogo atual · {entry.trackId.slice(0, 12)}</span></span>
          <span className="history-time">{dateTime(entry.startedAtMs)}</span>
        </div>;
        return <div className="history-track-wrap" key={entry.trackId + entry.startedAtMs + index}>
          <TrackRow track={track} active={player.current?.track.id === track.id} compact onPlay={() => player.playList([track], 0, "COLLECTION")} onFavorite={() => void updateFavorite(track)} onSimilar={() => void findSimilar(track)} onEnqueue={() => player.enqueue([track])} onAddToPlaylist={() => requestAddToPlaylist(track)} />
          <span className="history-time">{dateTime(entry.startedAtMs)}</span>
        </div>;
      })}</div>
    </section>)}</div> : <EmptyState title="Seu histórico está vazio" description="As faixas aparecem aqui depois que você começa a ouvir." icon={<HistoryIcon size={24} />} />;
  }
  else if (page === "settings") content = <SettingsPage user={user} onLogout={onLogout} onChangePassword={() => navigate("password")} onOpenAdmin={() => navigate("admin")} savePreferences={loadPreferences} />;
  else if (page === "password") content = <ChangePassword onDone={() => void updateAuthenticatedUser()} onCancel={() => navigate("settings")} />;
  else if (page === "admin") content = user.role === "OWNER" ? <AdminPanel /> : <EmptyState title="Acesso restrito" description="Somente o Owner da biblioteca pode acessar esta área." />;
  else content = <LibraryPage navigate={navigate} />;

  const searchSubmit = (event: FormEvent) => { event.preventDefault(); navigate("search"); };
  return (
    <div className="app-shell">
      <a className="skip-link" href="#main-content">Pular para o conteúdo principal</a>
      <div className="app-layout">
        <Sidebar page={page} playlists={playlists} navigate={navigate} onPlayPlaylist={(playlist) => playlist.tracks.length ? player.playList(playlist.tracks, 0) : navigate("playlists")} />
        <div className="app-workspace">
          <HeaderBar user={user} page={page} searchInput={searchInput} onSearch={handleSearch} navigate={navigate} onLogout={onLogout} />
          <main className="app-main" id="main-content">
            <PageHeader
              title={pageTitle}
              description={detailTitle ? `Faixas de ${detailTitle}.` : pageDescription[page]}
              actions={page === "playlists"
                ? <Button variant="primary" onClick={() => setEditor(null)}><PlusIcon size={16} className="button-icon" aria-hidden="true" /> Nova playlist</Button>
                : page === "home" && homeFeed
                  ? <Button variant="secondary" className="home-refresh-button" onClick={() => void refreshRecommendations()} disabled={refreshingHome || loading}><SparklesIcon size={16} className="button-icon" aria-hidden="true" /> {refreshingHome ? "Atualizando…" : homeFeed.profileStatus === "BUILDING" ? "Verificar andamento" : "Atualizar recomendações"}</Button>
                  : undefined}
            />
            {page === "search" && <form className="mobile-search-form" role="search" onSubmit={searchSubmit}>
              <label className="search-field" htmlFor="mobile-search-input"><SearchIcon size={18} aria-hidden="true" /><input id="mobile-search-input" name="q" type="search" placeholder="Pesquisar no seu acervo…" autoComplete="off" value={searchInput} onChange={(event) => onSearchInputChanged(event.target.value)} /></label>
            </form>}
            {content}
          </main>
        </div>
      </div>
      <nav className="bottom-navigation glass-surface" aria-label="Navegação móvel">
        <AppNavigationLink page="home" label="Início" icon="home" active={page === "home" || page === "mix"} onNavigate={navigate} mobile />
        <AppNavigationLink page="search" label="Buscar" icon="search" active={page === "search"} onNavigate={navigate} mobile />
        <AppNavigationLink page="library" label="Biblioteca" icon="music" active={["library", "tracks", "artists", "albums", "favorites", "playlists", "history"].includes(page)} onNavigate={navigate} mobile />
      </nav>
      <PlayerBar onFavorite={updateFavorite} navigate={navigate} />
      <PlaylistEditor initial={editor} onClose={() => setEditor(undefined)} onSaved={refreshPlaylists} />
      <Dialog open={!!deleteCandidate} onOpenChange={(open) => { if (!open) setDeleteCandidate(null); }}>
        <DialogContent className="confirm-dialog" aria-describedby="delete-playlist-description">
          <div className="dialog-heading"><div><p className="section-kicker">SUA COLEÇÃO</p><DialogTitle>Excluir playlist?</DialogTitle></div><IconTooltipButton label="Fechar" onClick={() => setDeleteCandidate(null)}><XIcon size={17} aria-hidden="true" /></IconTooltipButton></div>
          <DialogDescription id="delete-playlist-description">“{deleteCandidate?.name}” será removida da sua biblioteca. As faixas permanecem no acervo.</DialogDescription>
          <div className="form-actions"><Button variant="ghost" onClick={() => setDeleteCandidate(null)}>Cancelar</Button><Button variant="danger" onClick={() => void deletePlaylist()}>Excluir playlist</Button></div>
        </DialogContent>
      </Dialog>
      <Dialog open={!!trackToPlaylist} onOpenChange={(open) => { if (!open) setTrackToPlaylist(null); }}>
        <DialogContent className="playlist-picker-dialog" aria-describedby="playlist-picker-description">
          <div className="dialog-heading"><div><p className="section-kicker">ADICIONAR FAIXA</p><DialogTitle>Escolha uma playlist</DialogTitle></div><IconTooltipButton label="Fechar" onClick={() => setTrackToPlaylist(null)}><XIcon size={17} aria-hidden="true" /></IconTooltipButton></div>
          <DialogDescription id="playlist-picker-description">{trackToPlaylist?.title}</DialogDescription>
          <div className="playlist-picker-list" role="list">{playlists.map((playlist) => <button key={playlist.id} role="listitem" onClick={() => void addTrackToPlaylist(playlist)}><Artwork track={playlist.tracks[0]} mode="playlist" alt="" size={48} /><span><strong>{playlist.name}</strong><small>{playlist.tracks.length} faixas</small></span><ArrowRightIcon size={18} aria-hidden="true" /></button>)}</div>
        </DialogContent>
      </Dialog>
    </div>
  );

  function onSearchInputChanged(value: string) { setSearchInput(value); }
}

function SectionHeading({ title, description, action }: { title: string; description?: string; action?: ReactNode }) {
  return <div className="section-heading"><div><h2>{title}</h2>{description && <p>{description}</p>}</div>{action && <div className="section-heading-action">{action}</div>}</div>;
}

function SettingsPage({
  user,
  onLogout,
  onChangePassword,
  onOpenAdmin,
  savePreferences,
}: {
  user: User;
  onLogout: () => void;
  onChangePassword: () => void;
  onOpenAdmin: () => void;
  savePreferences: (next: Preferences) => Promise<void>;
}) {
  const player = usePlayer();
  const theme = useTheme();
  const [crossfadeDraft, setCrossfadeDraft] = useState(player.preferences.crossfadeSeconds);
  useEffect(() => { setCrossfadeDraft(player.preferences.crossfadeSeconds); }, [player.preferences.crossfadeSeconds]);
  const changePreference = (key: keyof Preferences, value: boolean | number) => {
    void savePreferences({ ...player.preferences, [key]: value });
  };
  const choices: { value: ThemePreference; label: string }[] = [
    { value: "light", label: "Claro" }, { value: "dark", label: "Escuro" }, { value: "system", label: "Sistema" },
  ];
  return (
    <div className="settings-layout">
      <SettingsGroup title="Aparência" description="Personalize a apresentação da biblioteca.">
        <SettingsItem title="Tema" description="Sistema acompanha a preferência do dispositivo." control={<fieldset className="theme-options" aria-label="Tema da interface">{choices.map((choice) => <label key={choice.value} className={theme.preference === choice.value ? "theme-option is-selected" : "theme-option"}><input type="radio" name="theme" value={choice.value} checked={theme.preference === choice.value} onChange={() => theme.setPreference(choice.value)} /><span>{choice.label}</span></label>)}</fieldset>} />
        <SettingsItem title="Reduzir transparência" description="Desativa o desfoque das superfícies translúcidas." control={<Switch checked={theme.reducedTransparency} onCheckedChange={theme.setReducedTransparency} aria-label="Reduzir transparência" />} />
      </SettingsGroup>
      <SettingsGroup title="Reprodução" description="Ajuste os controles que influenciam a transição entre faixas.">
        <SettingsItem title="Crossfade" description="Faz uma transição gradual entre as faixas." control={<Switch checked={player.preferences.crossfadeEnabled} onCheckedChange={(value) => changePreference("crossfadeEnabled", value)} aria-label="Crossfade" />} />
        <div className="settings-slider-item">
          <div className="settings-item-copy"><strong>Duração do crossfade</strong><span>{crossfadeDraft} segundos</span></div>
          <Slider value={crossfadeDraft} min={0} max={12} step={1} ariaLabel="Duração do crossfade em segundos" onValueChange={setCrossfadeDraft} />
          <Button variant="secondary" onClick={() => changePreference("crossfadeSeconds", crossfadeDraft)}>Salvar duração</Button>
        </div>
        <SettingsItem title="Aprender com meus hábitos" description="Usa seu histórico ao gerar recomendações." control={<Switch checked={player.preferences.learnFromHabits} onCheckedChange={(value) => changePreference("learnFromHabits", value)} aria-label="Aprender com meus hábitos" />} />
      </SettingsGroup>
      <SettingsGroup title="Conta" description="Acesso à biblioteca compartilhada.">
        <SettingsItem title="Usuário" description={user.role === "OWNER" ? "Owner da biblioteca" : "Membro da família"} control={<span className="settings-value">{user.username}</span>} />
        <SettingsItem title="Senha" description="Atualize sua senha de acesso." control={<Button variant="secondary" onClick={onChangePassword}>Alterar senha</Button>} />
        {user.role === "OWNER" && <SettingsItem title="Administração" description="Indexação do acervo e gerenciamento de membros." control={<Button variant="secondary" onClick={onOpenAdmin}>Abrir painel</Button>} />}
        <SettingsItem title="Sessão" description="Encerre o acesso neste dispositivo." control={<Button variant="ghost" onClick={onLogout}>Sair</Button>} />
      </SettingsGroup>
    </div>
  );
}

function AdminPanel() {
  const [members, setMembers] = useState<Member[]>([]);
  const [job, setJob] = useState<AnalysisJob | null>(null);
  const [username, setUsername] = useState("");
  const [busy, setBusy] = useState(false);
  const [membersError, setMembersError] = useState<string | null>(null);
  const [indexError, setIndexError] = useState<string | null>(null);
  const refreshMembers = useCallback(async () => {
    try {
      setMembers(await api.get<Member[]>("/api/admin/members"));
      setMembersError(null);
    } catch (reason) {
      setMembersError(errorForUser(reason, "Não foi possível carregar os membros."));
    }
  }, []);
  const refreshIndex = useCallback(async () => {
    try {
      setJob(await api.get<AnalysisJob>("/api/admin/index"));
      setIndexError(null);
    } catch (reason) {
      setIndexError(errorForUser(reason, "Não foi possível consultar a indexação."));
    }
  }, []);
  const refresh = useCallback(async () => {
    await Promise.all([refreshMembers(), refreshIndex()]);
  }, [refreshIndex, refreshMembers]);
  useEffect(() => { void refresh(); }, [refresh]);
  useEffect(() => {
    if (!job || !["QUEUED", "SCANNING", "RUNNING"].includes(job.status)) return;
    const timer = window.setInterval(() => { void refreshIndex(); }, 3000);
    return () => window.clearInterval(timer);
  }, [job?.status, job?.id, refreshIndex]);

  const createMember = async (event: FormEvent) => {
    event.preventDefault(); setBusy(true);
    try {
      const result = await api.post<{ user: Member; temporaryPassword: string }>("/api/admin/members", { username });
      toast.success("Conta criada", { description: `Senha temporária de ${result.user.username}: ${result.temporaryPassword}`, duration: 30000, action: { label: "Copiar senha", onClick: () => void copyTemporaryPassword(result.temporaryPassword) } });
      setUsername(""); await refresh();
    } catch (reason) { toast.error(errorForUser(reason, "Não foi possível criar esta conta.")); }
    finally { setBusy(false); }
  };
  const startIndex = async () => {
    setBusy(true);
    try {
      const result = await api.post<{ job: AnalysisJob; warning?: string | null }>("/api/admin/index?refreshMetadata=true");
      setJob(result.job); setIndexError(null);
      if (result.warning) toast.warning("Sincronização e análise acústica iniciadas", { description: result.warning });
      else toast.success("Sincronização, análise e atualização dos metadados iniciadas.");
    }
    catch (reason) { toast.error(errorForUser(reason, "Não foi possível iniciar a análise.")); }
    finally { setBusy(false); }
  };
  const pauseIndex = async () => {
    try { setJob(await api.post<AnalysisJob>("/api/admin/index/pause")); toast.message("A análise será pausada após o bloco atual."); }
    catch (reason) { toast.error(errorForUser(reason, "Não foi possível pausar a análise.")); }
  };
  const resetPassword = async (member: Member) => {
    try {
      const result = await api.post<{ temporaryPassword: string }>("/api/admin/members/" + encodeURIComponent(member.username) + "/reset-password");
      toast.success("Senha temporária de " + member.username, { description: result.temporaryPassword, duration: 30000, action: { label: "Copiar senha", onClick: () => void copyTemporaryPassword(result.temporaryPassword) } });
    } catch (reason) { toast.error(errorForUser(reason, "Não foi possível redefinir a senha.")); }
  };
  const toggleMember = async (member: Member, active: boolean) => {
    try {
      await api.patch("/api/admin/members/" + encodeURIComponent(member.username) + "/active", { active });
      await refresh();
      toast.success(active ? "Conta ativada" : "Conta desativada", { description: member.username });
    } catch (reason) { toast.error(errorForUser(reason, "Não foi possível atualizar a conta.")); }
  };

  const active = job && ["QUEUED", "SCANNING", "RUNNING"].includes(job.status);
  const interrupted = job?.status === "FAILED" && /interrupted by application restart/i.test(job.error ?? "");
  const progress = job?.total ? Math.min(100, Math.round(job.processed / job.total * 100)) : 0;
  const statusLabel = !job || job.status === "IDLE" ? "Ainda não iniciada" : interrupted ? "Interrompida" : ({ QUEUED: "Na fila", SCANNING: "Lendo arquivos", RUNNING: "Analisando", PAUSED: "Pausada", COMPLETED: "Concluída", FAILED: "Falha" }[job.status] ?? "Estado desconhecido");
  const statusDescription = !job || job.status === "IDLE"
    ? "Nenhuma tarefa de análise foi iniciada."
    : interrupted
      ? "A execução anterior foi interrompida na reinicialização."
      : job.error ?? (job.updatedAt
        ? "Atualizado " + new Intl.DateTimeFormat("pt-BR", { dateStyle: "medium", timeStyle: "short" }).format(new Date(job.updatedAt))
        : "Estado da análise disponível.");

  return (
    <div className="settings-layout admin-layout">
      <SettingsGroup title="Biblioteca" description="Catálogo, metadados e análise acústica do acervo compartilhado.">
        <div className="admin-job-status">
          <span className={"status-indicator " + (active ? "status-working" : job?.status === "COMPLETED" ? "status-complete" : job?.status === "FAILED" ? "status-error" : "")} />
          <div><strong>{statusLabel}</strong><span>{statusDescription}</span></div>
        </div>
        {indexError && <div className="admin-helper admin-helper-error" role="alert">{indexError} <Button variant="ghost" onClick={() => void refreshIndex()}>Tentar novamente</Button></div>}
        {job && <>
          <div className="admin-progress-label"><span>{progress}% concluído</span><span>{job.processed} de {job.total} faixas analisadas</span></div>
          <div className="progress-track" role="progressbar" aria-label="Progresso da análise acústica" aria-valuenow={progress} aria-valuemin={0} aria-valuemax={100}><span style={{ width: progress + "%" }} /></div>
          <dl className="admin-metrics">
            <div><dt>Músicas no catálogo</dt><dd>{job.total.toLocaleString("pt-BR")}</dd></div>
            <div><dt>Metadados lidos</dt><dd>{job.metadataProcessed.toLocaleString("pt-BR")}</dd></div>
            <div><dt>Embeddings prontos</dt><dd>{job.succeeded.toLocaleString("pt-BR")}</dd></div>
            <div><dt>Pendentes</dt><dd>{Math.max(0, job.total - job.processed).toLocaleString("pt-BR")}</dd></div>
            <div><dt>Falhas</dt><dd>{job.failed.toLocaleString("pt-BR")}</dd></div>
          </dl>
        </>}
        {interrupted && <p className="admin-helper">Os embeddings já gravados são preservados. Ao retomar, a análise sincroniza o catálogo e ignora as faixas sem alterações.</p>}
        {job?.status === "FAILED" && !interrupted && job.error && <p className="admin-helper admin-helper-error">{job.error}</p>}
        <div className="form-actions">
          <Button variant="primary" disabled={busy || !!active || !!indexError} onClick={() => void startIndex()}>{interrupted || job?.status === "PAUSED" ? "Sincronizar, analisar e atualizar metadados" : job?.status === "COMPLETED" ? "Sincronizar e analisar novamente" : "Sincronizar, analisar e atualizar metadados"}</Button>
          {!!active && <Button variant="secondary" onClick={() => void pauseIndex()}>Pausar após o bloco</Button>}
        </div>
      </SettingsGroup>
      <SettingsGroup title="Membros" description="Contas que podem acessar a biblioteca privada.">
        <form className="member-create" onSubmit={createMember}>
          <label htmlFor="new-member-username">Novo nome de usuário</label>
          <div><input id="new-member-username" name="username" autoComplete="off" spellCheck={false} value={username} onChange={(event) => setUsername(event.target.value)} pattern="[a-z0-9][a-z0-9._-]{1,39}" minLength={2} maxLength={40} required /><Button variant="primary" type="submit" disabled={busy}>{busy ? "Criando…" : "Criar membro"}</Button></div>
          <small>Use 2 a 40 caracteres: letras minúsculas, números, ponto, hífen ou sublinhado.</small>
        </form>
        {membersError && <div className="admin-helper admin-helper-error" role="alert">{membersError} <Button variant="ghost" onClick={() => void refreshMembers()}>Tentar novamente</Button></div>}
        <div className="member-list" role="list" aria-label="Membros cadastrados">{members.filter((member) => member.role === "MEMBER").map((member) => (
          <div className="member-item" role="listitem" key={member.id}>
            <span className="member-avatar">{member.username.slice(0, 1).toLocaleUpperCase("pt-BR")}</span>
            <span className="member-copy"><strong>{member.username}</strong><small>{member.passwordChangeRequired && member.active ? "Senha temporária pendente" : member.active ? "Ativo" : "Desativado"}</small></span>
            <Button variant="ghost" onClick={() => void resetPassword(member)}>Redefinir senha</Button>
            <label className="member-status-switch"><span className="sr-only">Ativar conta de {member.username}</span><Switch checked={member.active} onCheckedChange={(active) => void toggleMember(member, active)} aria-label={member.active ? `Desativar conta de ${member.username}` : `Ativar conta de ${member.username}`} /></label>
          </div>
        ))}</div>
        {!membersError && !members.some((member) => member.role === "MEMBER") && <p className="settings-note">Nenhum membro adicional cadastrado.</p>}
      </SettingsGroup>
    </div>
  );
}

function PlaylistEditor({ initial, onClose, onSaved }: { initial: Playlist | null | undefined; onClose: () => void; onSaved: () => void | Promise<void> }) {
  const [name, setName] = useState(initial?.name ?? "");
  const [keepInSmart, setKeepInSmart] = useState(initial?.keepInSmart ?? false);
  const [selectedIds, setSelectedIds] = useState<string[]>(initial?.tracks.map((track) => track.id) ?? []);
  const [selectedTracksSeed] = useState<Track[]>(initial?.tracks ?? []);
  const [search, setSearch] = useState("");
  const [debouncedSearch, setDebouncedSearch] = useState("");
  const [results, setResults] = useState<Track[]>([]);
  const [hasMore, setHasMore] = useState(false);
  const [loading, setLoading] = useState(false);
  const [saving, setSaving] = useState(false);
  const [loadError, setLoadError] = useState(false);
  const open = initial !== undefined;
  useEffect(() => { if (open) { setName(initial?.name ?? ""); setKeepInSmart(initial?.keepInSmart ?? false); setSelectedIds(initial?.tracks.map((track) => track.id) ?? []); setSearch(""); } }, [initial, open]);
  useEffect(() => { const timer = window.setTimeout(() => setDebouncedSearch(search.trim()), 180); return () => window.clearTimeout(timer); }, [search]);
  useEffect(() => {
    if (!open) return;
    let alive = true;
    setLoading(true); setLoadError(false);
    void api.get<Track[]>(tracksUrl({ limit: 80, query: debouncedSearch })).then((items) => {
      if (alive) { setResults(items); setHasMore(items.length === 80); }
    }).catch((reason) => {
      if (alive) { console.error("Failed to load playlist tracks", reason); setLoadError(true); }
    }).finally(() => { if (alive) setLoading(false); });
    return () => { alive = false; };
  }, [open, debouncedSearch]);
  const allVisibleTracks = useMemo(() => new Map([...selectedTracksSeed, ...results].map((track) => [track.id, track])), [selectedTracksSeed, results]);
  const selectedTracks = selectedIds.flatMap((id) => allVisibleTracks.has(id) ? [allVisibleTracks.get(id)!] : []);
  const toggleTrack = (id: string) => setSelectedIds((ids) => ids.includes(id) ? ids.filter((value) => value !== id) : [...ids, id]);
  const moveSelected = (index: number, direction: -1 | 1) => setSelectedIds((ids) => {
    const next = [...ids]; const destination = index + direction;
    if (destination < 0 || destination >= next.length) return ids;
    [next[index], next[destination]] = [next[destination]!, next[index]!];
    return next;
  });
  const loadMore = async () => {
    setLoading(true);
    try {
      const next = await api.get<Track[]>(tracksUrl({ limit: 80, offset: results.length, query: debouncedSearch }));
      setResults((items) => [...items, ...next]); setHasMore(next.length === 80);
    } catch (reason) { toast.error(errorForUser(reason, "Não foi possível carregar mais faixas.")); }
    finally { setLoading(false); }
  };
  const save = async (event: FormEvent) => {
    event.preventDefault();
    if (!name.trim()) return;
    setSaving(true);
    try {
      const payload = { name: name.trim(), trackIds: selectedIds, keepInSmart };
      if (initial) await api.put("/api/playlists/" + encodeURIComponent(initial.id), payload);
      else await api.post("/api/playlists", payload);
      await onSaved();
      toast.success(initial ? "Playlist atualizada" : "Playlist criada");
      onClose();
    } catch (reason) { toast.error(errorForUser(reason, "Não foi possível salvar a playlist.")); }
    finally { setSaving(false); }
  };

  return (
    <Dialog open={open} onOpenChange={(value) => { if (!value) onClose(); }}>
      <DialogContent className="playlist-editor-content" aria-describedby="playlist-editor-description">
        <form className="playlist-editor-form" onSubmit={(event) => void save(event)}>
          <header className="dialog-heading playlist-editor-header">
            <div><p className="section-kicker">SUA COLEÇÃO</p><DialogTitle>{initial ? "Editar playlist" : "Nova playlist"}</DialogTitle><DialogDescription id="playlist-editor-description">Escolha as faixas e organize a ordem da playlist.</DialogDescription></div>
            <IconTooltipButton label="Fechar editor" onClick={onClose}><XIcon size={17} aria-hidden="true" /></IconTooltipButton>
          </header>
          <div className="playlist-editor-scroll">
            <label className="form-field" htmlFor="playlist-name">Nome da playlist<input id="playlist-name" name="name" autoComplete="off" maxLength={120} value={name} onChange={(event) => setName(event.target.value)} required /></label>
            <div className="playlist-continuity-setting"><div><strong>Manter faixas juntas</strong><span>Priorize estas faixas em sequência nas recomendações.</span></div><Switch checked={keepInSmart} onCheckedChange={setKeepInSmart} aria-label="Manter faixas juntas" /></div>
            <details className="selected-order">
              <summary>Ordem da playlist <span>{selectedIds.length} faixas</span></summary>
              <div className="selected-order-list">{selectedTracks.length ? selectedTracks.map((track, index) => <div className="selected-order-row" key={track.id}>
                <span className="selected-order-number">{index + 1}</span><span className="selected-order-title">{track.title}</span>
                <IconTooltipButton label="Mover para cima" disabled={index === 0} onClick={() => moveSelected(index, -1)}><ArrowUpIcon size={16} aria-hidden="true" /></IconTooltipButton>
                <IconTooltipButton label="Mover para baixo" disabled={index === selectedTracks.length - 1} onClick={() => moveSelected(index, 1)}><ArrowDownIcon size={16} aria-hidden="true" /></IconTooltipButton>
              </div>) : <p className="settings-note">Nenhuma faixa selecionada.</p>}</div>
            </details>
            <label className="form-field" htmlFor="playlist-track-search">Adicionar músicas<input id="playlist-track-search" name="track-search" type="search" placeholder="Buscar no seu acervo…" autoComplete="off" value={search} onChange={(event) => setSearch(event.target.value)} /></label>
            {loadError ? <p className="form-error" role="status">Não foi possível carregar as músicas. Feche e abra o editor para tentar novamente.</p> : <div className="playlist-track-results" role="list" aria-label="Faixas do acervo">
              {results.map((track) => <label className="playlist-track-option" key={track.id} role="listitem">
                <input type="checkbox" checked={selectedIds.includes(track.id)} onChange={() => toggleTrack(track.id)} />
                <Artwork track={track} mode="track" alt="" size={42} />
                <span><strong>{track.title}</strong><small>{track.artist || "Artista desconhecido"}</small></span>
              </label>)}
              {loading && <div className="editor-loading">Carregando faixas…</div>}
              {!loading && !results.length && <div className="editor-loading">Nenhuma faixa encontrada.</div>}
              {!loading && hasMore && <Button variant="ghost" type="button" onClick={() => void loadMore()}>Carregar mais faixas</Button>}
            </div>}
          </div>
          <footer className="playlist-editor-footer"><span>{selectedIds.length} {selectedIds.length === 1 ? "faixa selecionada" : "faixas selecionadas"}</span><div><Button variant="ghost" type="button" onClick={onClose}>Cancelar</Button><Button variant="primary" type="submit" disabled={saving || !name.trim()}>{saving ? "Salvando…" : "Salvar playlist"}</Button></div></footer>
        </form>
      </DialogContent>
    </Dialog>
  );
}

function QueuePanel() {
  const player = usePlayer();
  return (
    <Dialog open={player.openQueue} onOpenChange={player.setOpenQueue}>
      <DialogContent className="queue-panel" overlayClassName="queue-overlay" aria-describedby="queue-description">
        <header className="queue-panel-header">
          <div><p className="section-kicker">AGORA TOCA</p><DialogTitle>Fila de reprodução</DialogTitle><DialogDescription id="queue-description">{player.queue.length} faixas a seguir.</DialogDescription></div>
          <IconTooltipButton label="Fechar fila" onClick={() => player.setOpenQueue(false)}><XIcon size={18} aria-hidden="true" /></IconTooltipButton>
        </header>
        {player.current && <section className="queue-current-track">
          <Artwork track={player.current.track} mode="track" alt="" size={58} priority />
          <span><small>Tocando agora</small><strong>{player.current.track.title}</strong><span>{player.current.track.artist || "Artista desconhecido"}</span></span>
          {player.current.smartSourced && <RecommendationIndicator />}
        </section>}
        <ScrollArea
          className="queue-list"
          viewportClassName="queue-list-viewport"
          viewportProps={{ role: "list", tabIndex: 0, "aria-label": "Próximas faixas" }}
        >{player.queue.map((entry, index) => <div className="queue-item" role="listitem" key={entry.track.id + ":" + index}>
          <IconTooltipButton className="queue-cover-button" label={"Tocar " + entry.track.title} onClick={() => player.playEntry(entry, player.queue.slice(index + 1), "QUEUED")}><Artwork track={entry.track} mode="track" alt="" size={48} /></IconTooltipButton>
          <button className="queue-track-copy" onClick={() => player.playEntry(entry, player.queue.slice(index + 1), "QUEUED")}><strong>{entry.track.title}</strong><span>{entry.track.artist || "Artista desconhecido"}</span></button>
          <div className="queue-item-controls">
            {entry.smartSourced && <RecommendationIndicator />}
            <div className="queue-item-actions">
              <IconTooltipButton label="Mover para cima" disabled={index === 0} onClick={() => player.moveQueueItem(index, -1)}><ArrowUpIcon size={16} aria-hidden="true" /></IconTooltipButton>
              <IconTooltipButton label="Mover para baixo" disabled={index === player.queue.length - 1} onClick={() => player.moveQueueItem(index, 1)}><ArrowDownIcon size={16} aria-hidden="true" /></IconTooltipButton>
              <IconTooltipButton label="Remover da fila" onClick={() => player.removeFromQueue(index)}><XIcon size={16} aria-hidden="true" /></IconTooltipButton>
            </div>
          </div>
        </div>)}</ScrollArea>
        {!player.queue.length && <EmptyState title="Sua fila está vazia" description="Reproduza uma faixa ou peça recomendações para continuar ouvindo." icon={<AudioLinesIcon size={24} />} />}
        <footer className="queue-panel-footer">
          <Button variant="primary" className="queue-recommend-button" onClick={() => void player.requestSmartQueue()} disabled={!player.current || player.smartLoading}>
            <SparklesIcon className="button-icon" size={16} aria-hidden="true" /> {player.smartLoading ? "Preparando recomendações…" : "Recomendar"}
          </Button>
        </footer>
      </DialogContent>
    </Dialog>
  );
}

function PlayerBar({ onFavorite, navigate }: { onFavorite: (track: Track) => Promise<boolean>; navigate: (page: Page) => void }) {
  const player = usePlayer();
  const [expanded, setExpanded] = useState(false);
  const [favorite, setFavorite] = useState(Boolean(player.current?.track.favorite));
  const [favoriteBusy, setFavoriteBusy] = useState(false);
  const duration = (player.current?.track.durationMs ?? 0) / 1000;
  useEffect(() => { setFavorite(Boolean(player.current?.track.favorite)); }, [player.current?.track.id, player.current?.track.favorite]);
  const toggleFavorite = async () => {
    const track = player.current?.track;
    if (!track || favoriteBusy) return;
    setFavoriteBusy(true);
    try { if (await onFavorite({ ...track, favorite })) setFavorite((value) => !value); }
    finally { setFavoriteBusy(false); }
  };
  const repeatLabel = player.repeat === "off" ? "Ativar repetição" : player.repeat === "all" ? "Repetir uma faixa" : "Desativar repetição";
  const cycleRepeat = () => player.setRepeat(player.repeat === "off" ? "all" : player.repeat === "all" ? "one" : "off");
  const controls = (
    <div className="player-controls">
      <IconTooltipButton label={player.shuffle ? "Desativar ordem aleatória" : "Ativar ordem aleatória"} className={"icon-button player-toggle" + (player.shuffle ? " is-on" : "")} aria-pressed={player.shuffle} onClick={() => player.setShuffle(!player.shuffle)}><WaypointsIcon size={18} aria-hidden="true" /></IconTooltipButton>
      <IconTooltipButton label="Faixa anterior" onClick={player.previous}><ArrowLeftIcon size={18} aria-hidden="true" /></IconTooltipButton>
      <IconTooltipButton label={player.playing ? "Pausar" : "Reproduzir"} className="icon-button play-control" onClick={player.togglePlayback}>{player.playing ? <PauseIcon size={21} aria-hidden="true" /> : <PlayIcon size={21} aria-hidden="true" />}</IconTooltipButton>
      <IconTooltipButton label="Próxima faixa" onClick={() => player.next(true)}><ArrowRightIcon size={18} aria-hidden="true" /></IconTooltipButton>
      <IconTooltipButton label={repeatLabel} className={"icon-button player-toggle" + (player.repeat !== "off" ? " is-on" : "")} aria-pressed={player.repeat !== "off"} onClick={cycleRepeat}><span className="repeat-control"><RotateCWIcon size={18} aria-hidden="true" />{player.repeat === "one" && <small>1</small>}</span></IconTooltipButton>
    </div>
  );
  return <>
    <GlassSurface className="player-dock" role="region" aria-label="Player de música">
      <div className="player-track-info">
        <Artwork track={player.current?.track} mode="track" alt="" size={54} priority />
        <button className="player-track-copy" onClick={() => player.current ? setExpanded(true) : navigate("tracks")}>
          <strong>{player.current?.track.title ?? "LatentJam"}</strong>
          <span>{player.current?.track.artist || (player.current ? "Artista desconhecido" : "Escolha uma música para começar")}</span>
        </button>
        {player.current && player.current.smartSourced && <RecommendationIndicator />}
        <IconTooltipButton label={favorite ? "Remover dos favoritos" : "Adicionar aos favoritos"} className={"icon-button player-favorite" + (favorite ? " is-on" : "")} aria-pressed={favorite} disabled={!player.current || favoriteBusy} onClick={() => void toggleFavorite()}><HeartIcon size={18} aria-hidden="true" /></IconTooltipButton>
      </div>
      <div className="player-center">
        {controls}
        <div className="seek-row"><span>{formatTime(player.time)}</span><Slider value={player.time} max={Math.max(duration, 1)} step={0.25} ariaLabel="Posição da faixa" onValueChange={player.seek} /><span>{duration ? formatTime(duration) : "—:—"}</span></div>
      </div>
      <div className="player-right">
        <div className="volume-control"><VolumeIcon size={18} aria-hidden="true" /><Slider value={player.volume * 100} ariaLabel="Volume" onValueChange={(value) => player.setVolume(value / 100)} /></div>
        <span className="player-right-divider" aria-hidden="true" />
        <Tooltip>
          <TooltipTrigger asChild>
            <Button variant="ghost" className="player-queue-trigger" aria-label="Abrir fila de reprodução" onClick={() => player.setOpenQueue(true)}>
              <AudioLinesIcon className="button-icon" size={17} aria-hidden="true" />
              <span className="player-queue-label">Fila{player.queue.length ? ` · ${player.queue.length}` : ""}</span>
            </Button>
          </TooltipTrigger>
          <TooltipContent>Fila de reprodução{player.queue.length ? ` · ${player.queue.length} faixas` : ""}</TooltipContent>
        </Tooltip>
      </div>
      <div className="mini-player">
        <button className="mini-player-track" onClick={() => player.current ? setExpanded(true) : navigate("tracks")} aria-label={player.current ? "Expandir player de " + player.current.track.title : "Explorar músicas"}>
          <Artwork track={player.current?.track} mode="track" alt="" size={46} priority />
          <span><strong>{player.current?.track.title ?? "LatentJam"}</strong><small>{player.current?.track.artist || (player.current ? "Artista desconhecido" : "Escolha uma música")}</small></span>
        </button>
        <IconTooltipButton label={player.playing ? "Pausar" : "Reproduzir"} className="icon-button mini-play-control" onClick={player.togglePlayback} disabled={!player.current}>{player.playing ? <PauseIcon size={19} aria-hidden="true" /> : <PlayIcon size={19} aria-hidden="true" />}</IconTooltipButton>
        <div className="mini-progress" role="progressbar" aria-label="Progresso da faixa" aria-valuenow={duration ? Math.round(player.time / duration * 100) : 0} aria-valuemin={0} aria-valuemax={100}><span style={{ width: (duration ? player.time / duration * 100 : 0) + "%" }} /></div>
      </div>
    </GlassSurface>
    <QueuePanel />
    <Dialog open={expanded} onOpenChange={setExpanded}>
      <DialogContent className="expanded-player" aria-describedby="expanded-player-description">
        <div className="expanded-player-top"><span>TOCANDO AGORA</span><IconTooltipButton label="Fechar player" onClick={() => setExpanded(false)}><XIcon size={18} aria-hidden="true" /></IconTooltipButton></div>
        <ScrollArea
          className="expanded-player-scroll"
          viewportClassName="expanded-player-viewport"
          viewportProps={{ role: "region", tabIndex: 0, "aria-label": "Conteúdo do player expandido" }}
        >
          <div className="expanded-player-content">
            {player.current ? <>
              <Artwork track={player.current.track} mode="album" alt={player.current.track.album ? `Capa de ${player.current.track.album}` : "Capa da faixa"} size={420} priority className="expanded-artwork" />
              <div className="expanded-track-heading"><div><h2 id="expanded-player-description">{player.current.track.title}</h2><p>{player.current.track.artist || "Artista desconhecido"}{player.current.track.album ? ` · ${player.current.track.album}` : ""}</p></div><IconTooltipButton label={favorite ? "Remover dos favoritos" : "Adicionar aos favoritos"} className={"icon-button" + (favorite ? " is-on" : "")} aria-pressed={favorite} disabled={favoriteBusy} onClick={() => void toggleFavorite()}><HeartIcon size={22} aria-hidden="true" /></IconTooltipButton></div>
              <div className="expanded-seek"><Slider value={player.time} max={Math.max(duration, 1)} step={0.25} ariaLabel="Posição da faixa" onValueChange={player.seek} /><div><span>{formatTime(player.time)}</span><span>{duration ? formatTime(duration) : "—:—"}</span></div></div>
              {controls}
              <section className="expanded-inline-queue" aria-labelledby="expanded-inline-queue-title">
                <header className="expanded-inline-queue-header">
                  <h3 id="expanded-inline-queue-title">A seguir</h3>
                  <span>{player.queue.length} {player.queue.length === 1 ? "faixa" : "faixas"}</span>
                </header>
                {player.queue.length ? <div className="expanded-inline-queue-list" role="list" aria-label="Próximas faixas">
                  {player.queue.map((entry, index) => <div className="queue-item" role="listitem" key={entry.track.id + ":" + index}>
                    <IconTooltipButton className="queue-cover-button" label={"Tocar " + entry.track.title} onClick={() => player.playEntry(entry, player.queue.slice(index + 1), "QUEUED")}><Artwork track={entry.track} mode="track" alt="" size={48} /></IconTooltipButton>
                    <button className="queue-track-copy" onClick={() => player.playEntry(entry, player.queue.slice(index + 1), "QUEUED")}><strong>{entry.track.title}</strong><span>{entry.track.artist || "Artista desconhecido"}</span></button>
                    <div className="queue-item-controls">
                      {entry.smartSourced && <RecommendationIndicator />}
                      <div className="queue-item-actions">
                        <IconTooltipButton label="Mover para cima" disabled={index === 0} onClick={() => player.moveQueueItem(index, -1)}><ArrowUpIcon size={16} aria-hidden="true" /></IconTooltipButton>
                        <IconTooltipButton label="Mover para baixo" disabled={index === player.queue.length - 1} onClick={() => player.moveQueueItem(index, 1)}><ArrowDownIcon size={16} aria-hidden="true" /></IconTooltipButton>
                        <IconTooltipButton label="Remover da fila" onClick={() => player.removeFromQueue(index)}><XIcon size={16} aria-hidden="true" /></IconTooltipButton>
                      </div>
                    </div>
                  </div>)}
                </div> : <p className="expanded-inline-queue-empty">A fila está vazia.</p>}
                <Button variant="primary" className="expanded-inline-recommend-button" onClick={() => void player.requestSmartQueue()} disabled={player.smartLoading}>
                  <SparklesIcon className="button-icon" size={16} aria-hidden="true" /> {player.smartLoading ? "Preparando recomendações…" : "Recomendar"}
                </Button>
              </section>
            </> : <EmptyState title="Escolha uma música" description="O player mantém a reprodução ao navegar pela biblioteca." icon={<AudioLinesIcon size={28} />} action={<Button onClick={() => { setExpanded(false); navigate("tracks"); }}>Explorar músicas</Button>} />}
          </div>
        </ScrollArea>
      </DialogContent>
    </Dialog>
  </>;
}

function copyTemporaryPassword(password: string) {
  void navigator.clipboard.writeText(password).then(() => toast.success("Senha copiada")).catch(() => toast.error("Não foi possível copiar a senha."));
}

export default function App() {
  return (
    <ThemeProvider>
      <TooltipProvider delayDuration={350}>
        <PlayerProvider>
          <Toaster position="top-right" closeButton />
          <LoginOrFirstRun />
        </PlayerProvider>
      </TooltipProvider>
    </ThemeProvider>
  );
}
