import type { HomeFeedItem } from "../../api";
import { Artwork } from "./artwork";

function formatDuration(durationMs: number | null): string | null {
  if (!durationMs || durationMs <= 0) return null;
  const minutes = Math.floor(durationMs / 60_000);
  return `${minutes} min`;
}

export function MixCard({ item, onOpen }: { item: HomeFeedItem; onOpen: (mixId: string) => void }) {
  const mixId = item.mixId ?? item.id;
  const metadata = [
    item.trackCount === null ? null : `${item.trackCount} ${item.trackCount === 1 ? "faixa" : "faixas"}`,
    formatDuration(item.durationMs),
  ].filter(Boolean).join(" · ");

  return (
    <button
      className="collection-card mix-card"
      type="button"
      aria-label={`Abrir mix ${item.title}`}
      disabled={!item.available || !mixId}
      onClick={() => onOpen(mixId)}
    >
      <Artwork mode="playlist" artwork={item.artwork} src={item.artworkUrl} alt={`Capa do mix ${item.title}`} size={240} />
      <span className="collection-card-copy">
        <strong>{item.title}</strong>
        {item.description && <span>{item.description}</span>}
        <small>{metadata || item.artistNames.slice(0, 2).join(" · ") || "Recomendações para você"}</small>
      </span>
    </button>
  );
}
