import { useEffect, useRef, useState, type CSSProperties } from "react";
import type { ArtworkCandidate, ArtworkDescriptor, ArtworkFallback, ArtworkPalette, ArtworkRuntimeState, ArtworkVisualState, Track } from "../../api";
import { AudioLinesIcon } from "../ui/audio-lines";

type ArtworkMode = "track" | "album" | "artist" | "playlist";

type ResolvedArtwork = {
  state: ArtworkVisualState;
  url: string;
  provider: string | null;
  type: string | null;
  sourceEntityType: string | null;
  sourceEntityId: string | null;
  paletteId: string | null;
  palette: ArtworkPalette | null;
  templateId: string | null;
  artworkRevision: number | null;
  fallback: ArtworkFallback | null;
};

const ARTWORK_CANDIDATE_TIMEOUT_MS = 8_000;
let artworkVisibilityObserver: IntersectionObserver | null = null;
const artworkVisibilityCallbacks = new Map<Element, () => void>();

export function Artwork({
  track,
  trackId,
  src,
  artwork,
  alt,
  mode = "album",
  fallbackText,
  loading = false,
  size = 56,
  priority = false,
  className = "",
}: {
  track?: Track | null;
  trackId?: string | null;
  src?: string | null;
  artwork?: ArtworkDescriptor | null;
  alt?: string;
  mode?: ArtworkMode;
  fallbackText?: string;
  loading?: boolean;
  size?: number;
  priority?: boolean;
  className?: string;
}) {
  const descriptor = artwork ?? track?.artwork ?? null;
  const candidates = resolveCandidates(descriptor, src, track?.coverUrl, trackId);
  const fallback = descriptor?.fallback ?? null;
  const nameParts = (fallbackText ?? track?.album ?? "").trim().split(/\s+/u);
  const initials = nameParts.slice(0, 2).map((part) => Array.from(part)[0] ?? "").join("").toLocaleUpperCase("pt-BR") || null;
  const description = alt ?? (track?.album ? "Capa do álbum " + track.album : "Capa do álbum");
  const showGeneratedCopy = mode !== "artist" && size >= 96;
  const candidateKey = JSON.stringify({
    loading,
    revision: descriptor?.artworkRevision ?? null,
    fallback: fallback ? [fallback.templateId, fallback.paletteId] : null,
    candidates: candidates.map((candidate) => [
      candidate.state,
      candidate.url,
      candidate.paletteId,
      candidate.templateId,
      candidate.fallback ? [candidate.fallback.templateId, candidate.fallback.paletteId] : null,
      candidate.artworkRevision,
    ]),
  });

  return (
    <span
      className={"artwork artwork-" + mode + (className ? " " + className : "")}
      style={{ "--artwork-size": size + "px" } as CSSProperties}
      aria-busy={loading || undefined}
    >
      <ArtworkContent
        key={candidateKey}
        candidates={candidates}
        fallback={fallback}
        loading={loading}
        description={description}
        initials={mode === "artist" ? initials : null}
        isArtist={mode === "artist"}
        showGeneratedCopy={showGeneratedCopy}
        iconSize={Math.min(size * 0.36, 28)}
        priority={priority}
      />
    </span>
  );
}

function ArtworkContent({
  candidates,
  fallback,
  loading,
  description,
  initials,
  isArtist,
  showGeneratedCopy,
  iconSize,
  priority,
}: {
  candidates: ResolvedArtwork[];
  fallback: ArtworkFallback | null;
  loading: boolean;
  description: string;
  initials: string | null;
  isArtist: boolean;
  showGeneratedCopy: boolean;
  iconSize: number;
  priority: boolean;
}) {
  const [candidateIndex, setCandidateIndex] = useState(0);
  const [loaded, setLoaded] = useState(false);
  const imageRef = useRef<HTMLImageElement>(null);
  const candidate = candidates[candidateIndex];

  useEffect(() => {
    if (loading || !candidate || loaded) return;
    const image = imageRef.current;
    if (!image) return;

    let timeout: number | null = null;
    const startTimeout = () => {
      timeout = window.setTimeout(() => {
        setCandidateIndex((index) => index === candidateIndex ? Math.min(index + 1, candidates.length) : index);
      }, ARTWORK_CANDIDATE_TIMEOUT_MS);
    };
    let stopObserving = () => {};
    if (priority) startTimeout();
    else stopObserving = observeArtworkNearViewport(image, startTimeout);

    return () => {
      stopObserving();
      if (timeout !== null) window.clearTimeout(timeout);
    };
  }, [candidate?.url, candidateIndex, candidates.length, loaded, loading, priority]);

  if (loading) {
    return <span className="artwork-media artwork-loading" data-artwork-state="LOADING" aria-hidden="true"><AudioLinesIcon size={iconSize} aria-hidden="true" /></span>;
  }

  if (candidate) {
    const generated = candidate.state === "GENERATED";
    const state: ArtworkRuntimeState = loaded ? candidate.state : "LOADING";
    const paletteId = generated ? candidate.paletteId ?? candidate.palette?.id ?? "ONE_UI" : null;

    return (
      <span
        className="artwork-media"
        data-artwork-state={state}
        data-palette-id={paletteId ?? undefined}
        data-artwork-provider={candidate.provider ?? undefined}
        data-artwork-type={candidate.type ?? undefined}
        data-artwork-source={candidate.sourceEntityType ?? undefined}
        aria-busy={!loaded || undefined}
      >
        {!loaded && <span className="artwork-loading-indicator" aria-hidden="true"><AudioLinesIcon size={iconSize} /></span>}
        <img
          ref={imageRef}
          src={candidate.url}
          alt={description}
          width="256"
          height="256"
          key={candidate.url}
          loading={priority ? "eager" : "lazy"}
          fetchPriority={priority ? "high" : "auto"}
          decoding="async"
          onLoad={() => setLoaded(true)}
          onError={() => {
            setLoaded(false);
            setCandidateIndex((index) => Math.min(index + 1, candidates.length));
          }}
        />
        {generated && isArtist && (candidate.fallback?.monogram || fallback?.monogram || initials) && (
          <span className="artwork-initials artwork-generated-monogram" aria-hidden="true">
            {candidate.fallback?.monogram || fallback?.monogram || initials}
          </span>
        )}
      </span>
    );
  }

  const generatedCandidate = [...candidates].reverse().find((item) => item.state === "GENERATED");
  const generatedFallback = fallback ?? generatedCandidate?.fallback ?? null;
  const generatedPalette = generatedFallback?.palette ?? generatedCandidate?.palette ?? null;
  const generatedPaletteId = generatedFallback?.paletteId ?? generatedCandidate?.paletteId ?? generatedPalette?.id ?? (generatedPalette ? "ONE_UI" : null);
  const generatedTitle = generatedFallback?.title;
  const generatedSubtitle = generatedFallback?.subtitle;
  const generatedCopy = showGeneratedCopy && Boolean(generatedTitle || generatedSubtitle);

  return (
    <span
      className="artwork-media artwork-fallback-media"
      data-artwork-state="GENERATED"
      data-palette-id={generatedPaletteId ?? "ONE_UI"}
      data-template-id={generatedFallback?.templateId ?? candidates.at(-1)?.templateId ?? undefined}
      style={paletteStyle(generatedPalette)}
      role="img"
      aria-label={description}
    >
      <span className="artwork-fallback" aria-hidden="true">
        {generatedFallback?.monogram || initials ? <span className="artwork-initials">{generatedFallback?.monogram || initials}</span> : <AudioLinesIcon size={iconSize} aria-hidden="true" />}
      </span>
      {generatedCopy && <span className="artwork-generated-copy" aria-hidden="true">
        {generatedTitle && <strong>{generatedTitle}</strong>}
        {generatedSubtitle && <small>{generatedSubtitle}</small>}
      </span>}
    </span>
  );
}

function resolveCandidates(
  descriptor: ArtworkDescriptor | null,
  explicitSrc?: string | null,
  trackCoverUrl?: string | null,
  trackId?: string | null,
): ResolvedArtwork[] {
  const descriptorEntries: ArtworkCandidate[] = descriptor
    ? [
        ...(descriptor.url ? [descriptor] : []),
        ...(descriptor.alternatives ?? []),
      ]
    : [];
  const raw = [
    ...descriptorEntries,
    ...(explicitSrc ? [{ url: explicitSrc }] : []),
    ...(trackCoverUrl ? [{ url: trackCoverUrl }] : []),
    ...(trackId ? [{ url: "/api/tracks/" + encodeURIComponent(trackId) + "/cover" }] : []),
  ];
  const unique = new Set<string>();

  return raw.flatMap((candidate) => {
    const url = candidate.url?.trim();
    if (!url || unique.has(url)) return [];
    unique.add(url);
    const state = visualState(candidate);
    return [{
      state,
      url,
      provider: candidate.provider ?? null,
      type: candidate.type ?? null,
      sourceEntityType: candidate.sourceEntityType ?? null,
      sourceEntityId: candidate.sourceEntityId ?? null,
      paletteId: candidate.paletteId ?? null,
      palette: candidate.palette ?? (state === "GENERATED" && descriptor && visualState(descriptor) === "GENERATED" ? descriptor.palette ?? null : null),
      templateId: candidate.templateId ?? null,
      artworkRevision: candidate.artworkRevision ?? null,
      fallback: candidate.fallback ?? null,
    }];
  });
}

function visualState(candidate: ArtworkCandidate): ArtworkVisualState {
  if (candidate.state === "GENERATED" || candidate.generated || candidate.provider === "LATENTJAM_FALLBACK" || candidate.representationType?.startsWith("GENERATED_") === true) return "GENERATED";
  if (candidate.state === "INHERITED" || candidate.state === "HERDADO" || candidate.inherited || candidate.representationType === "INHERITED_ARTWORK") return "HERDADO";
  return "REAL";
}

function paletteStyle(palette: ArtworkPalette | null | undefined): CSSProperties {
  if (!palette) return {};
  const styles: Record<string, string> = {};
  const colors: Record<string, string | undefined> = {
    "--artwork-palette-primary": palette.primaryColor,
    "--artwork-palette-secondary": palette.secondaryColor,
    "--artwork-palette-accent": palette.accentColor,
    "--artwork-palette-foreground": palette.textColor,
    "--artwork-palette-shape": palette.shapeColor,
    "--artwork-palette-shape-secondary": palette.shapeSecondaryColor,
  };
  for (const [variable, value] of Object.entries(colors)) {
    if (value && isValidCssColor(value)) styles[variable] = value;
  }
  if (Number.isFinite(palette.shapeOpacity)) styles["--artwork-palette-shape-opacity"] = `${Math.round(Math.max(0, Math.min(1, palette.shapeOpacity)) * 100)}%`;
  if (Number.isFinite(palette.secondaryShapeOpacity)) styles["--artwork-palette-secondary-opacity"] = `${Math.round(Math.max(0, Math.min(1, palette.secondaryShapeOpacity)) * 100)}%`;
  return styles as CSSProperties;
}

function isValidCssColor(value: string): boolean {
  if (typeof CSS !== "undefined" && typeof CSS.supports === "function") return CSS.supports("color", value);
  return /^#[\da-f]{3,8}$/iu.test(value) || /^(rgb|hsl)a?\([\d\s.,%/+-]+\)$/iu.test(value);
}

function observeArtworkNearViewport(element: Element, callback: () => void): () => void {
  if (typeof IntersectionObserver === "undefined") {
    callback();
    return () => {};
  }

  artworkVisibilityObserver ??= new IntersectionObserver((entries) => {
    entries.forEach((entry) => {
      if (!entry.isIntersecting) return;
      const onVisible = artworkVisibilityCallbacks.get(entry.target);
      if (!onVisible) return;
      artworkVisibilityCallbacks.delete(entry.target);
      artworkVisibilityObserver?.unobserve(entry.target);
      onVisible();
    });
  }, { rootMargin: "200px" });

  artworkVisibilityCallbacks.set(element, callback);
  artworkVisibilityObserver.observe(element);

  return () => {
    artworkVisibilityCallbacks.delete(element);
    artworkVisibilityObserver?.unobserve(element);
  };
}
