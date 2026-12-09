import type { Album, Artist, HomeFeedSection, RecommendationFeedback, Track } from "../../api";
import { AlbumCard } from "./album-card";
import { Artwork } from "./artwork";
import { ArtistCard } from "./artist-card";
import { MixCard } from "./mix-card";
import { TrackRow } from "./track-row";

function displayCopy(value: string | null | undefined): string {
  return (value ?? "").replace(/\bSMART\b/giu, "").replace(/\s{2,}/gu, " ").replace(/\s+([,.])/gu, "$1").trim();
}

type Props = {
  section: HomeFeedSection;
  activeTrackId?: string;
  onPlayTracks: (tracks: Track[], index: number, surface: string) => void;
  onFavorite: (track: Track) => void;
  onSimilar: (track: Track) => void;
  onEnqueue: (track: Track) => void;
  onAddToPlaylist: (track: Track) => void;
  onFeedback: (trackId: string, feedback: RecommendationFeedback) => void;
  onOpenMix: (mixId: string) => void;
  onOpenArtist: (artist: Artist) => void;
  onOpenAlbum: (album: Album) => void;
};

export function RecommendationSection({
  section,
  activeTrackId,
  onPlayTracks,
  onFavorite,
  onSimilar,
  onEnqueue,
  onAddToPlaylist,
  onFeedback,
  onOpenMix,
  onOpenArtist,
  onOpenAlbum,
}: Props) {
  const trackItems = section.items.filter((item) => item.type === "TRACK");
  const playableTracks = trackItems.flatMap((item) => item.available && item.track ? [item.track] : []);
  const collectionItems = section.items.filter((item) => item.type !== "TRACK");
  const description = displayCopy(section.description || section.context) || undefined;
  const title = section.type === "SMART_MIXES" ? "Mixes recomendados" : displayCopy(section.title) || "Recomendados";

  if (!section.items.length) return null;

  return (
    <section className="home-section" aria-labelledby={`home-section-${section.id}`}>
      <header className="section-heading">
        <div>
          <h2 id={`home-section-${section.id}`}>{title}</h2>
          {description && <p>{description}</p>}
        </div>
      </header>
      {trackItems.length > 0 && <div className="track-list" role="list">
        {trackItems.map((item) => {
          const track = item.track;
          const index = track ? playableTracks.indexOf(track) : -1;
          if (!track || !item.available) return (
            <div className="track-row unavailable-row" role="listitem" key={item.id} aria-label={`${item.title}, indisponível`}>
              <Artwork track={track} artwork={item.artwork} src={item.artworkUrl} mode="track" alt="Capa indisponível" size={52} />
              <span className="track-main-copy"><span className="track-title">{item.title}</span><span className="track-meta">{displayCopy(item.description) || "Faixa indisponível no acervo"}</span></span>
            </div>
          );
          return <TrackRow
            key={item.id}
            track={track}
            active={activeTrackId === track.id}
            compact
            onPlay={() => onPlayTracks(playableTracks, index, "FOR_YOU")}
            onFavorite={() => onFavorite(track)}
            onSimilar={() => onSimilar(track)}
            onRecommendationFeedback={(feedback) => onFeedback(track.id, feedback)}
            onEnqueue={() => onEnqueue(track)}
            onAddToPlaylist={() => onAddToPlaylist(track)}
            artwork={item.artwork}
          />;
        })}
      </div>}
      {collectionItems.length > 0 && <div className="horizontal-collection-row">
        {collectionItems.map((item) => {
          if (item.type === "MIX") return <MixCard key={item.id} item={{ ...item, title: displayCopy(item.title), description: displayCopy(item.description) || null }} onOpen={onOpenMix} />;
          if (item.type === "ARTIST") {
            const artist: Artist = { name: displayCopy(item.artistName || item.title), trackCount: item.trackCount ?? 0, coverTrackId: null, artworkUrl: item.artwork?.url ?? item.artworkUrl, artwork: item.artwork };
            return <ArtistCard key={item.id} artist={artist} onOpen={() => onOpenArtist(artist)} />;
          }
          const album: Album = {
            name: displayCopy(item.albumName || item.title),
            artist: displayCopy(item.artistName || item.artistNames.join(", ")) || null,
            year: null,
            trackCount: item.trackCount ?? 0,
            coverTrackId: null,
            artworkUrl: item.artwork?.url ?? item.artworkUrl,
            artwork: item.artwork,
          };
          return <AlbumCard key={item.id} album={album} onOpen={() => onOpenAlbum(album)} />;
        })}
      </div>}
    </section>
  );
}
