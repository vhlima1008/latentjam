import { PlayIcon } from "../ui/play";
import { Button } from "../ui/button";
import { Artwork } from "../music/artwork";
import type { ArtworkDescriptor } from "../../api";

export function FocusBlock({
  title,
  description,
  artwork,
  actionLabel,
  onAction,
  secondaryLabel,
  onSecondaryAction,
}: {
  title: string;
  description: string;
  artwork?: { src?: string | null; descriptor?: ArtworkDescriptor | null; label?: string };
  actionLabel: string;
  onAction: () => void;
  secondaryLabel?: string;
  onSecondaryAction?: () => void;
}) {
  return (
    <section className="focus-block" aria-labelledby="focus-block-title">
      <div className="focus-block-copy">
        <p className="section-kicker">CONTINUAÇÃO INTELIGENTE</p>
        <h2 id="focus-block-title">{title}</h2>
        <p>{description}</p>
        <div className="focus-block-actions">
          <Button variant="primary" onClick={onAction}>
            <PlayIcon className="button-icon" size={16} aria-hidden="true" />
            {actionLabel}
          </Button>
          {secondaryLabel && onSecondaryAction && <Button variant="ghost" onClick={onSecondaryAction}>{secondaryLabel}</Button>}
        </div>
      </div>
      {artwork && <Artwork className="focus-block-artwork" artwork={artwork.descriptor} src={artwork.src} alt={artwork.label ?? "Capa da faixa selecionada"} size={176} />}
    </section>
  );
}
