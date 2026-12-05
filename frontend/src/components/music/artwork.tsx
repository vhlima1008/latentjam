import { AudioLinesIcon } from "../ui/audio-lines";
import type { Track } from "../../api";
import { useState, type CSSProperties } from "react";

type ArtworkMode = "track" | "album" | "artist" | "playlist";

export function Artwork({
  track,
  trackId,
  src,
  alt,
  mode = "album",
  fallbackText,
  size = 56,
  priority = false,
  className = "",
}: {
  track?: Track | null;
  trackId?: string | null;
  src?: string | null;
  alt?: string;
  mode?: ArtworkMode;
  fallbackText?: string;
  size?: number;
  priority?: boolean;
  className?: string;
}) {
  const image = src ?? track?.coverUrl ?? (trackId ? "/api/tracks/" + encodeURIComponent(trackId) + "/cover" : null);
  const [first = "", second = ""] = (fallbackText ?? track?.album ?? "").trim().split(/\s+/u);
  const initials = (first.slice(0, 1) + second.slice(0, 1)).toLocaleUpperCase("pt-BR") || null;
  const description = alt ?? (track?.album ? "Capa do álbum " + track.album : "Capa do álbum");

  return (
    <span className={"artwork artwork-" + mode + (className ? " " + className : "")} style={{ "--artwork-size": size + "px" } as CSSProperties}>
      {image ? (
        <ArtworkImage key={image} src={image} alt={description} priority={priority} fallback={mode === "artist" ? initials : null} />
      ) : (
        <span className="artwork-fallback" aria-label={description || undefined} role={description ? "img" : undefined} aria-hidden={description ? undefined : true}>
          {mode === "artist" && initials ? <span className="artwork-initials">{initials}</span> : <AudioLinesIcon size={Math.min(size * 0.36, 28)} aria-hidden="true" />}
        </span>
      )}
    </span>
  );
}

function ArtworkImage({ src, alt, priority, fallback }: { src: string; alt: string; priority: boolean; fallback: string | null }) {
  const [failed, setFailed] = useState(false);
  if (failed) return <span className="artwork-fallback" aria-label={alt ? alt + " — indisponível" : undefined} role={alt ? "img" : undefined} aria-hidden={alt ? undefined : true}>{fallback ? <span className="artwork-initials">{fallback}</span> : <AudioLinesIcon size={22} aria-hidden="true" />}</span>;
  return (
    <img
      src={src}
      alt={alt}
      width="256"
      height="256"
      loading={priority ? "eager" : "lazy"}
      fetchPriority={priority ? "high" : "auto"}
      decoding="async"
      onError={() => setFailed(true)}
    />
  );
}
