import type { ArtworkDescriptor, RecommendationFeedback, Track } from "../../api";
import { Artwork } from "./artwork";
import { ArrowRightIcon } from "../ui/arrow-right";
import { HeartIcon } from "../ui/heart";
import { MenuIcon } from "../ui/menu";
import { PlayIcon } from "../ui/play";
import { PlusIcon } from "../ui/plus";
import { SparklesIcon } from "../ui/sparkles";
import { XIcon } from "../ui/x";
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuLabel,
  DropdownMenuSeparator,
  DropdownMenuTrigger,
} from "../ui/dropdown-menu";
import { Tooltip, TooltipContent, TooltipTrigger } from "../ui/tooltip";

const formatTime = (seconds: number) => {
  const safe = Math.max(0, Math.floor(Number.isFinite(seconds) ? seconds : 0));
  return Math.floor(safe / 60) + ":" + String(safe % 60).padStart(2, "0");
};

export function TrackRow({
  track,
  active = false,
  onPlay,
  onFavorite,
  onSimilar,
  onRecommendationFeedback,
  onEnqueue,
  onAddToPlaylist,
  artwork,
  compact = false,
}: {
  track: Track;
  active?: boolean;
  onPlay: () => void;
  onFavorite?: () => void;
  onSimilar?: () => void;
  onRecommendationFeedback?: (feedback: RecommendationFeedback) => void;
  onEnqueue?: () => void;
  onAddToPlaylist?: () => void;
  artwork?: ArtworkDescriptor | null;
  compact?: boolean;
}) {
  const duration = track.durationMs ? formatTime(track.durationMs / 1000) : "—";

  return (
    <div className={"track-row" + (active ? " is-playing" : "") + (compact ? " track-row-compact" : "")} role="listitem" aria-current={active ? "true" : undefined}>
      <Tooltip>
        <TooltipTrigger asChild>
          <button className="track-art-action" onClick={onPlay} aria-label={active ? "Reproduzir " + track.title : "Tocar " + track.title}>
            <Artwork track={track} artwork={artwork} mode="track" alt="" size={52} />
            <span className="track-art-play" aria-hidden="true"><PlayIcon size={18} /></span>
          </button>
        </TooltipTrigger>
        <TooltipContent side="top">Tocar {track.title}</TooltipContent>
      </Tooltip>
      <button className="track-main-copy" onClick={onPlay}>
        <span className="track-title">{track.title}</span>
        <span className="track-meta">
          <span>{track.artist || "Artista desconhecido"}</span>
          {track.album && !compact && <><span aria-hidden="true">·</span><span>{track.album}</span></>}
        </span>
      </button>
      {active && <span className="track-playing-indicator">Tocando</span>}
      {!compact && track.genre && <span className="track-genre">{track.genre}</span>}
      <span className="track-duration" aria-label={track.durationMs ? "Duração " + duration : "Duração indisponível"}>{duration}</span>
      <DropdownMenu>
        <Tooltip>
          <TooltipTrigger asChild>
            <DropdownMenuTrigger asChild>
              <button className="icon-button track-menu-trigger" aria-label={"Mais ações para " + track.title}>
                <MenuIcon size={18} aria-hidden="true" />
              </button>
            </DropdownMenuTrigger>
          </TooltipTrigger>
          <TooltipContent side="top">Mais ações</TooltipContent>
        </Tooltip>
        <DropdownMenuContent align="end" className="track-menu">
          <DropdownMenuLabel>{track.title}</DropdownMenuLabel>
          <DropdownMenuSeparator />
          {onEnqueue && <DropdownMenuItem onSelect={onEnqueue}><ArrowRightIcon size={16} aria-hidden="true" /> Reproduzir a seguir</DropdownMenuItem>}
          {onAddToPlaylist && <DropdownMenuItem onSelect={onAddToPlaylist}><PlusIcon size={16} aria-hidden="true" /> Adicionar a uma playlist</DropdownMenuItem>}
          {onSimilar && <DropdownMenuItem onSelect={onSimilar}><SparklesIcon size={16} aria-hidden="true" /> Encontrar faixas parecidas</DropdownMenuItem>}
          {onRecommendationFeedback && <>
            <DropdownMenuSeparator />
            <DropdownMenuItem onSelect={() => onRecommendationFeedback("LIKE")}><HeartIcon size={16} aria-hidden="true" /> Gostei desta recomendação</DropdownMenuItem>
            <DropdownMenuItem onSelect={() => onRecommendationFeedback("NOT_INTERESTED")}><XIcon size={16} aria-hidden="true" /> Não tenho interesse</DropdownMenuItem>
          </>}
          {onFavorite && <>
            <DropdownMenuSeparator />
            <DropdownMenuItem onSelect={onFavorite}><HeartIcon size={16} aria-hidden="true" /> {track.favorite ? "Remover dos favoritos" : "Adicionar aos favoritos"}</DropdownMenuItem>
          </>}
        </DropdownMenuContent>
      </DropdownMenu>
    </div>
  );
}
