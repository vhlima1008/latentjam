import type { Playlist, Track } from "../../api";
import { Artwork } from "./artwork";
import { Button } from "../ui/button";
import { IconTooltipButton } from "../ui/icon-tooltip-button";
import { PlayIcon } from "../ui/play";
import { SettingsIcon } from "../ui/settings";
import { XIcon } from "../ui/x";

function PlaylistMosaic({ tracks }: { tracks: Track[] }) {
  return (
    <span className="playlist-mosaic" role="img" aria-label={tracks.length ? `Mosaico com capas da playlist, ${tracks.length} faixas` : "Playlist sem faixas"}>
      {[0, 1, 2, 3].map((index) => {
        const track = tracks[index];
        return track
          ? <Artwork key={track.id} track={track} mode="playlist" alt="" size={80} />
          : <Artwork key={index} mode="playlist" alt="" size={80} />;
      })}
    </span>
  );
}

export function PlaylistCard({
  playlist,
  onPlay,
  onEdit,
  onDelete,
  onSelectTrack,
}: {
  playlist: Playlist;
  onPlay: () => void;
  onEdit: () => void;
  onDelete: () => void;
  onSelectTrack: (track: Track, index: number) => void;
}) {
  return (
    <article className="playlist-card">
      <PlaylistMosaic tracks={playlist.tracks} />
      <div className="playlist-card-heading">
        <div className="playlist-card-title">
          <h2>{playlist.name}</h2>
          <p>{playlist.tracks.length} {playlist.tracks.length === 1 ? "faixa" : "faixas"}{playlist.keepInSmart ? " · Faixas agrupadas" : ""}</p>
        </div>
        <div className="playlist-card-actions">
          <IconTooltipButton label="Editar playlist" onClick={onEdit}><SettingsIcon size={17} aria-hidden="true" /></IconTooltipButton>
          <IconTooltipButton label="Excluir playlist" className="icon-button destructive-icon-button" onClick={onDelete}><XIcon size={17} aria-hidden="true" /></IconTooltipButton>
        </div>
      </div>
      <Button variant="secondary" className="playlist-play-button" onClick={onPlay} disabled={!playlist.tracks.length}>
        <PlayIcon className="button-icon" size={16} aria-hidden="true" /> Reproduzir
      </Button>
      {playlist.tracks.length > 0 && <div className="playlist-preview" role="list" aria-label={`Faixas em ${playlist.name}`}>
        {playlist.tracks.slice(0, 4).map((track, index) => (
          <button role="listitem" key={track.id} onClick={() => onSelectTrack(track, index)}>
            <span>{track.title}</span><small>{track.artist || "Artista desconhecido"}</small>
          </button>
        ))}
      </div>}
    </article>
  );
}
