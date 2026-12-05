import type { Artist } from "../../api";
import { Artwork } from "./artwork";

export function ArtistCard({ artist, onOpen }: { artist: Artist; onOpen: () => void }) {
  return (
    <button className="collection-card artist-card" onClick={onOpen}>
      <Artwork mode="artist" src={artist.artworkUrl} trackId={artist.coverTrackId} fallbackText={artist.name} alt={"Imagem de " + artist.name} size={240} />
      <span className="collection-card-copy">
        <strong>{artist.name}</strong>
        <span>{artist.trackCount} {artist.trackCount === 1 ? "faixa" : "faixas"}</span>
      </span>
    </button>
  );
}
