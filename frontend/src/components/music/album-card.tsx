import type { Album } from "../../api";
import { Artwork } from "./artwork";

export function AlbumCard({ album, onOpen }: { album: Album; onOpen: () => void }) {
  return (
    <button className="collection-card album-card" onClick={onOpen}>
      <Artwork mode="album" artwork={album.artwork} src={album.artworkUrl} trackId={album.coverTrackId} alt={"Capa do álbum " + album.name} size={240} />
      <span className="collection-card-copy">
        <strong>{album.name}</strong>
        <span>{album.artist || "Artista desconhecido"}</span>
        <small>{[album.year, `${album.trackCount} ${album.trackCount === 1 ? "faixa" : "faixas"}`].filter(Boolean).join(" · ")}</small>
      </span>
    </button>
  );
}
