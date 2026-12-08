import {
  createContext,
  useCallback,
  useContext,
  useEffect,
  useMemo,
  useRef,
  useState,
  type PropsWithChildren,
} from "react";
import { api, type Preferences, type Track } from "./api";

export interface QueueEntry {
  track: Track;
  smartSourced: boolean;
  transcoded?: boolean;
  startedAs?: string;
  surface?: string;
}

type RepeatMode = "off" | "all" | "one";

interface PlayerContextValue {
  current: QueueEntry | null;
  queue: QueueEntry[];
  time: number;
  playing: boolean;
  volume: number;
  shuffle: boolean;
  repeat: RepeatMode;
  smartEnabled: boolean;
  smartLoading: boolean;
  preferences: Preferences;
  playList: (tracks: Track[], index: number, surface?: string) => void;
  playEntry: (entry: QueueEntry, rest?: QueueEntry[], startKind?: string, previousOutcome?: { completed: boolean; skipped: boolean }) => void;
  togglePlayback: () => void;
  stopPlayback: () => void;
  next: (skipped?: boolean) => void;
  previous: () => void;
  seek: (seconds: number) => void;
  setVolume: (value: number) => void;
  setShuffle: (value: boolean) => void;
  setRepeat: (value: RepeatMode) => void;
  setSmartEnabled: (value: boolean) => void;
  requestSmartQueue: () => Promise<void>;
  removeFromQueue: (index: number) => void;
  moveQueueItem: (index: number, direction: -1 | 1) => void;
  enqueue: (tracks: Track[]) => void;
  updatePreferences: (value: Preferences) => void;
  savePreferences: (value: Preferences) => Promise<void>;
  openQueue: boolean;
  setOpenQueue: (value: boolean) => void;
  error: string | null;
}

const PlayerContext = createContext<PlayerContextValue | null>(null);

const defaultPreferences: Preferences = { crossfadeEnabled: true, crossfadeSeconds: 5, learnFromHabits: true };

export function PlayerProvider({ children }: PropsWithChildren) {
  const [current, setCurrent] = useState<QueueEntry | null>(null);
  const [queue, setQueueState] = useState<QueueEntry[]>([]);
  const [activeSlot, setActiveSlot] = useState<0 | 1>(0);
  const [time, setTime] = useState(0);
  const [playing, setPlaying] = useState(false);
  const [volume, setVolumeState] = useState(0.82);
  const [shuffle, setShuffleState] = useState(false);
  const [repeat, setRepeat] = useState<RepeatMode>("off");
  const [smartEnabled, setSmartEnabled] = useState(true);
  const [smartLoading, setSmartLoading] = useState(false);
  const [preferences, setPreferences] = useState(defaultPreferences);
  const [openQueue, setOpenQueue] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const audioRefs = useRef<[HTMLAudioElement | null, HTMLAudioElement | null]>([null, null]);
  const activeSlotRef = useRef<0 | 1>(0);
  const currentRef = useRef<QueueEntry | null>(null);
  const queueRef = useRef<QueueEntry[]>([]);
  const playingRef = useRef(false);
  const volumeRef = useRef(0.82);
  const preferencesRef = useRef(defaultPreferences);
  const repeatRef = useRef<RepeatMode>("off");
  const smartRef = useRef(true);
  const startTimeRef = useRef(Date.now());
  const playbackEventIdRef = useRef<string | null>(null);
  const offsetRef = useRef(0);
  const playedMsRef = useRef(0);
  const lastPositionRef = useRef<number | null>(null);
  const contextRef = useRef<AudioContext | null>(null);
  const gainsRef = useRef<[GainNode | null, GainNode | null]>([null, null]);
  const crossfadingRef = useRef(false);
  const crossfadeTimerRef = useRef<number | null>(null);
  const smartPendingRef = useRef(false);
  const smartPromiseRef = useRef<Promise<void> | null>(null);
  const smartEmptyResultTrackRef = useRef<string | null>(null);
  const playedStackRef = useRef<QueueEntry[]>([]);
  const cycleRef = useRef<QueueEntry[]>([]);
  const navigationContextRef = useRef("QUEUE");

  const setQueue = useCallback((entries: QueueEntry[]) => {
    queueRef.current = entries;
    setQueueState(entries);
  }, []);

  const assignSource = useCallback((slot: 0 | 1, entry: QueueEntry, from = 0) => {
    const audio = audioRefs.current[slot];
    if (!audio) return;
    audio.pause();
    audio.dataset.trackId = entry.track.id;
    audio.dataset.transcoded = entry.transcoded ? "true" : "false";
    audio.src = entry.transcoded
      ? `${entry.track.audioUrl.replace(/\/audio$/, "/transcode")}?from=${Math.max(0, from).toFixed(3)}`
      : entry.track.audioUrl;
    audio.load();
  }, []);

  const ensureAudioGraph = useCallback(() => {
    if (typeof window === "undefined" || !window.AudioContext) return null;
    const context = contextRef.current ?? new AudioContext();
    contextRef.current = context;
    for (const slot of [0, 1] as const) {
      const audio = audioRefs.current[slot];
      if (audio && !gainsRef.current[slot]) {
        const source = context.createMediaElementSource(audio);
        const gain = context.createGain();
        gain.gain.value = activeSlotRef.current === slot ? 1 : 0;
        source.connect(gain).connect(context.destination);
        gainsRef.current[slot] = gain;
      }
    }
    return context;
  }, []);

  const recordCurrent = useCallback((completed: boolean, skipped: boolean) => {
    const entry = currentRef.current;
    if (!entry) return;
    const durationMs = entry.track.durationMs;
    void api.post("/api/history", {
      eventId: playbackEventIdRef.current,
      trackId: entry.track.id,
      startedAtMs: startTimeRef.current,
      playedMs: Math.max(0, Math.round(playedMsRef.current)),
      durationMs,
      completed,
      skipped,
      smartSourced: entry.smartSourced,
      startKind: skipped ? "SKIP_NEXT" : (entry.startedAs ?? "UNKNOWN"),
      surface: entry.surface ?? navigationContextRef.current,
      albumParent: false,
      shuffleOff: !shuffle,
    }).catch(() => undefined);
  }, [shuffle]);

  useEffect(() => {
    const heartbeat = window.setInterval(() => {
      if (playingRef.current && currentRef.current) recordCurrent(false, false);
    }, 15_000);
    return () => window.clearInterval(heartbeat);
  }, [recordCurrent]);

  const playEntry = useCallback((entry: QueueEntry, rest: QueueEntry[] = [], startKind = "PICK", previousOutcome = { completed: false, skipped: false }) => {
    smartEmptyResultTrackRef.current = null;
    if (currentRef.current) {
      recordCurrent(previousOutcome.completed, previousOutcome.skipped);
      playedStackRef.current.push(currentRef.current);
      if (playedStackRef.current.length > 100) playedStackRef.current.shift();
    }
    if (crossfadeTimerRef.current !== null) window.clearTimeout(crossfadeTimerRef.current);
    if (crossfadingRef.current && contextRef.current) {
      const now = contextRef.current.currentTime;
      gainsRef.current.forEach((gain, index) => {
        if (!gain) return;
        gain.gain.cancelScheduledValues(now);
        gain.gain.setValueAtTime(index === activeSlotRef.current ? 1 : 0, now);
      });
    }
    crossfadingRef.current = false;
    const slot = activeSlotRef.current;
    const otherSlot = (1 - slot) as 0 | 1;
    const oldAudio = audioRefs.current[otherSlot];
    if (oldAudio) {
      oldAudio.pause();
      oldAudio.removeAttribute("src");
      oldAudio.dataset.trackId = "";
      oldAudio.load();
    }
    setQueue(rest);
    const started = { ...entry, startedAs: startKind };
    currentRef.current = started;
    navigationContextRef.current = started.surface ?? (startKind === "PICK" ? "COLLECTION" : "QUEUE");
    setCurrent(started);
    offsetRef.current = 0;
    playedMsRef.current = 0;
    lastPositionRef.current = null;
    startTimeRef.current = Date.now();
    playbackEventIdRef.current = crypto.randomUUID();
    setTime(0);
    setError(null);
    assignSource(slot, started);
    const audio = audioRefs.current[slot];
    if (audio) {
      audio.volume = volumeRef.current;
      const context = ensureAudioGraph();
      if (context?.state === "suspended") void context.resume();
      void audio.play().then(() => {
        playingRef.current = true;
        setPlaying(true);
        recordCurrent(false, false);
      }).catch(() => {
        playingRef.current = false;
        setPlaying(false);
        setError("Toque em reproduzir para iniciar o áudio neste navegador.");
      });
    }
  }, [assignSource, ensureAudioGraph, recordCurrent, setQueue]);

  const preloadNext = useCallback((entry: QueueEntry) => {
    const slot = (1 - activeSlotRef.current) as 0 | 1;
    const audio = audioRefs.current[slot];
    if (!audio || audio.dataset.trackId === entry.track.id && audio.dataset.transcoded === (entry.transcoded ? "true" : "false")) return;
    audio.pause();
    audio.dataset.trackId = entry.track.id;
    audio.dataset.transcoded = entry.transcoded ? "true" : "false";
    audio.src = entry.transcoded
      ? `${entry.track.audioUrl.replace(/\/audio$/, "/transcode")}?from=0`
      : entry.track.audioUrl;
    audio.preload = "auto";
    audio.load();
  }, []);

  const requestSmartQueue = useCallback((): Promise<void> => {
    if (smartPromiseRef.current) return smartPromiseRef.current;
    const seed = currentRef.current;
    if (!seed) return Promise.resolve();
    smartPendingRef.current = true;
    setSmartLoading(true);
    const task = (async () => {
      try {
        const tracks = await api.post<Track[]>("/api/smart/queue", {
          seedTrackId: seed.track.id,
          length: 20,
          excludedTrackIds: queueRef.current.map((item) => item.track.id),
        });
        if (currentRef.current?.track.id !== seed.track.id) return;
        const existing = new Set([seed.track.id, ...queueRef.current.map((item) => item.track.id)]);
        const additions = tracks.filter((track) => !existing.has(track.id)).map((track) => ({ track, smartSourced: true }));
        if (additions.length) {
          smartEmptyResultTrackRef.current = null;
          setQueue([...queueRef.current, ...additions]);
        } else {
          // A zero-result response must not retrigger automatic prefetch for this same track.
          // The explicit "Recomendar" action can still retry, and starting another track resets this guard.
          smartEmptyResultTrackRef.current = seed.track.id;
        }
      } catch (reason) {
        console.error("Falha ao gerar recomendações", reason);
        smartEmptyResultTrackRef.current = seed.track.id;
        setError("Não foi possível gerar recomendações.");
      } finally {
        smartPendingRef.current = false;
        setSmartLoading(false);
        smartPromiseRef.current = null;
      }
    })();
    smartPromiseRef.current = task;
    return task;
  }, [setQueue]);

  const setShuffle = useCallback((enabled: boolean) => {
    setShuffleState(enabled);
    if (!enabled) return;
    const shuffled = [...queueRef.current];
    for (let index = shuffled.length - 1; index > 0; index--) {
      const other = Math.floor(Math.random() * (index + 1));
      [shuffled[index], shuffled[other]] = [shuffled[other]!, shuffled[index]!];
    }
    setQueue(shuffled);
  }, [setQueue]);

  const advance = useCallback((skipped = false) => {
    if (!currentRef.current) return;
    if (repeatRef.current === "one" && !skipped) {
      const active = audioRefs.current[activeSlotRef.current];
      if (active) {
        active.currentTime = 0;
        void active.play();
      }
      recordCurrent(true, false);
      startTimeRef.current = Date.now();
      playedMsRef.current = 0;
      return;
    }
    const next = queueRef.current[0];
    if (next) {
      playEntry(next, queueRef.current.slice(1), "AUTO", { completed: !skipped, skipped });
      return;
    }
    if (repeatRef.current === "all") {
      const cycle = cycleRef.current;
      if (cycle.length) playEntry(cycle[0]!, cycle.slice(1), "AUTO", { completed: !skipped, skipped });
      else {
        recordCurrent(!skipped, skipped);
        playingRef.current = false;
        setPlaying(false);
      }
      return;
    }
    if (smartRef.current) {
      void requestSmartQueue().then(() => {
        const first = queueRef.current[0];
        if (first) playEntry(first, queueRef.current.slice(1), "AUTO", { completed: !skipped, skipped });
        else {
          recordCurrent(!skipped, skipped);
          playingRef.current = false;
          setPlaying(false);
        }
      });
    } else {
      recordCurrent(!skipped, skipped);
      playingRef.current = false;
      setPlaying(false);
    }
  }, [playEntry, recordCurrent, requestSmartQueue]);

  const crossfade = useCallback(() => {
    const entry = currentRef.current;
    const next = queueRef.current[0];
    if (!entry || !next || !preferencesRef.current.crossfadeEnabled || crossfadingRef.current) return;
    const active = audioRefs.current[activeSlotRef.current];
    const nextSlot = (1 - activeSlotRef.current) as 0 | 1;
    const upcoming = audioRefs.current[nextSlot];
    const gainOut = gainsRef.current[activeSlotRef.current];
    const gainIn = gainsRef.current[nextSlot];
    if (!active || !upcoming || !gainOut || !gainIn || upcoming.dataset.trackId !== next.track.id || upcoming.readyState < 2) return;
    const duration = active.duration || (entry.track.durationMs ?? 0) / 1000;
    const nextDuration = upcoming.duration || (next.track.durationMs ?? 0) / 1000;
    const fadeSeconds = Math.min(preferencesRef.current.crossfadeSeconds, duration / 2, nextDuration / 2);
    if (fadeSeconds <= 0 || duration - active.currentTime > fadeSeconds || active.currentTime <= 0) return;
    const context = contextRef.current;
    if (!context) return;
    crossfadingRef.current = true;
    if (context.state === "suspended") void context.resume();
    const now = context.currentTime;
    gainOut.gain.cancelScheduledValues(now);
    gainIn.gain.cancelScheduledValues(now);
    gainOut.gain.setValueAtTime(1, now);
    gainIn.gain.setValueAtTime(0, now);
    gainOut.gain.linearRampToValueAtTime(0, now + fadeSeconds);
    gainIn.gain.linearRampToValueAtTime(1, now + fadeSeconds);
    upcoming.currentTime = 0;
    upcoming.volume = volumeRef.current;
    void upcoming.play().catch(() => {
      gainOut.gain.cancelScheduledValues(context.currentTime);
      gainIn.gain.cancelScheduledValues(context.currentTime);
      gainOut.gain.setValueAtTime(1, context.currentTime);
      gainIn.gain.setValueAtTime(0, context.currentTime);
      crossfadingRef.current = false;
    });
    crossfadeTimerRef.current = window.setTimeout(() => {
      if (currentRef.current?.track.id !== entry.track.id) return;
      const oldSlot = activeSlotRef.current;
      active.pause();
      active.currentTime = 0;
      activeSlotRef.current = nextSlot;
      setActiveSlot(nextSlot);
      setQueue(queueRef.current.slice(1));
      recordCurrent(true, false);
      playedStackRef.current.push(entry);
      const started = { ...next, startedAs: "AUTO" };
      currentRef.current = started;
      setCurrent(started);
      startTimeRef.current = Date.now();
      playedMsRef.current = 0;
      lastPositionRef.current = null;
      offsetRef.current = 0;
      setTime(0);
      gainsRef.current[oldSlot]?.gain.setValueAtTime(0, context.currentTime);
      gainsRef.current[nextSlot]?.gain.setValueAtTime(1, context.currentTime);
      crossfadingRef.current = false;
    }, fadeSeconds * 1000);
  }, [recordCurrent, setQueue]);

  const playList = useCallback((tracks: Track[], index: number, surface = "COLLECTION") => {
    const selected = tracks[index];
    if (!selected) return;
    navigationContextRef.current = surface;
    cycleRef.current = tracks.slice(index).map((track) => ({ track, smartSourced: false, startedAs: "PICK", surface }));
    playEntry({ track: selected, smartSourced: false, surface }, tracks.slice(index + 1).map((track) => ({ track, smartSourced: false, surface })), "PICK");
  }, [playEntry]);

  const enqueue = useCallback((tracks: Track[]) => {
    const ids = new Set([currentRef.current?.track.id, ...queueRef.current.map((entry) => entry.track.id)]);
    const additions = tracks.filter((track) => !ids.has(track.id)).map((track) => ({ track, smartSourced: false }));
    setQueue([...queueRef.current, ...additions]);
  }, [setQueue]);

  const togglePlayback = useCallback(() => {
    const currentEntry = currentRef.current;
    if (!currentEntry) return;
    const audio = audioRefs.current[activeSlotRef.current];
    if (!audio) return;
    const context = ensureAudioGraph();
    if (context?.state === "suspended") void context.resume();
    if (audio.paused) {
      void audio.play().then(() => {
        playingRef.current = true;
        setPlaying(true);
      }).catch(() => setError("A reprodução precisa ser iniciada por uma ação do usuário."));
    } else {
      audio.pause();
      audioRefs.current[(1 - activeSlotRef.current) as 0 | 1]?.pause();
      playingRef.current = false;
      setPlaying(false);
    }
  }, [ensureAudioGraph]);

  const stopPlayback = useCallback(() => {
    recordCurrent(false, false);
    if (crossfadeTimerRef.current !== null) window.clearTimeout(crossfadeTimerRef.current);
    crossfadingRef.current = false;
    if (contextRef.current) {
      const now = contextRef.current.currentTime;
      gainsRef.current.forEach((gain) => {
        gain?.gain.cancelScheduledValues(now);
        gain?.gain.setValueAtTime(0, now);
      });
    }
    audioRefs.current.forEach((audio) => {
      if (!audio) return;
      audio.pause();
      audio.removeAttribute("src");
      audio.dataset.trackId = "";
      audio.load();
    });
    currentRef.current = null;
    setCurrent(null);
    setQueue([]);
    setTime(0);
    setPlaying(false);
    playingRef.current = false;
    playedStackRef.current = [];
    cycleRef.current = [];
  }, [recordCurrent, setQueue]);

  const seek = useCallback((seconds: number) => {
    const entry = currentRef.current;
    const audio = audioRefs.current[activeSlotRef.current];
    if (!entry || !audio) return;
    const bounded = Math.max(0, Math.min(seconds, (entry.track.durationMs ?? 0) / 1000));
    if (entry.transcoded) {
      const updated = { ...entry, transcoded: true };
      currentRef.current = updated;
      setCurrent(updated);
      offsetRef.current = bounded;
      assignSource(activeSlotRef.current, updated, bounded);
      void audio.play().catch(() => undefined);
    } else {
      audio.currentTime = bounded;
      offsetRef.current = 0;
    }
    setTime(bounded);
    lastPositionRef.current = bounded;
  }, [assignSource]);

  const previous = useCallback(() => {
    const audio = audioRefs.current[activeSlotRef.current];
    if (audio && time > 3) {
      seek(0);
      return;
    }
    const prior = playedStackRef.current.pop();
    if (prior) {
      const currentEntry = currentRef.current;
      playEntry(prior, currentEntry ? [currentEntry, ...queueRef.current] : queueRef.current, "SKIP_PREVIOUS", { completed: false, skipped: true });
    } else seek(0);
  }, [playEntry, seek, time]);

  const setVolume = useCallback((value: number) => {
    const bounded = Math.max(0, Math.min(1, value));
    volumeRef.current = bounded;
    setVolumeState(bounded);
    audioRefs.current.forEach((audio) => { if (audio) audio.volume = bounded; });
  }, []);

  const updatePreferences = useCallback((value: Preferences) => {
    preferencesRef.current = value;
    setPreferences(value);
  }, []);

  const savePreferences = useCallback(async (value: Preferences) => {
    updatePreferences(value);
    await api.put("/api/preferences", value);
  }, [updatePreferences]);

  const removeFromQueue = useCallback((index: number) => setQueue(queueRef.current.filter((_, i) => i !== index)), [setQueue]);
  const moveQueueItem = useCallback((index: number, direction: -1 | 1) => {
    const nextIndex = index + direction;
    if (nextIndex < 0 || nextIndex >= queueRef.current.length) return;
    const next = [...queueRef.current];
    [next[index], next[nextIndex]] = [next[nextIndex]!, next[index]!];
    setQueue(next);
  }, [setQueue]);

  const updateAudioRefs = useCallback(() => {
    const active = audioRefs.current[activeSlotRef.current];
    if (!active) return;
    active.volume = volumeRef.current;
  }, []);

  const onTimeUpdate = useCallback((slot: 0 | 1) => {
    if (slot !== activeSlotRef.current) return;
    const audio = audioRefs.current[slot];
    const entry = currentRef.current;
    if (!audio || !entry) return;
    const absolute = offsetRef.current + audio.currentTime;
    setTime(absolute);
    const previousPosition = lastPositionRef.current;
    if (!audio.paused && previousPosition !== null) {
      const delta = absolute - previousPosition;
      if (delta > 0 && delta < 2) playedMsRef.current += delta * 1000;
    }
    lastPositionRef.current = absolute;
    crossfade();
  }, [crossfade]);

  const onAudioError = useCallback((slot: 0 | 1) => {
    if (slot !== activeSlotRef.current) return;
    const entry = currentRef.current;
    if (!entry || entry.transcoded) {
      setError("Não foi possível reproduzir este arquivo de áudio.");
      return;
    }
    const encoded = { ...entry, transcoded: true };
    currentRef.current = encoded;
    setCurrent(encoded);
    setError("Convertendo este formato para reprodução no navegador…");
    assignSource(slot, encoded);
    void audioRefs.current[slot]?.play().catch(() => setError("A reprodução deste formato não está disponível."));
  }, [assignSource]);

  useEffect(() => {
    currentRef.current = current;
  }, [current]);
  useEffect(() => {
    queueRef.current = queue;
  }, [queue]);
  useEffect(() => {
    activeSlotRef.current = activeSlot;
    updateAudioRefs();
  }, [activeSlot, updateAudioRefs]);
  useEffect(() => {
    volumeRef.current = volume;
    audioRefs.current.forEach((audio) => { if (audio) audio.volume = volume; });
  }, [volume]);
  useEffect(() => { preferencesRef.current = preferences; }, [preferences]);
  useEffect(() => { repeatRef.current = repeat; }, [repeat]);
  useEffect(() => { smartRef.current = smartEnabled; }, [smartEnabled]);

  useEffect(() => {
    const next = queue[0];
    if (next) preloadNext(next);
    else if (current && smartEnabled && queue.length < 3 && !smartPendingRef.current && smartEmptyResultTrackRef.current !== current.track.id) {
      void requestSmartQueue();
    }
  }, [current, queue, smartEnabled, preloadNext, requestSmartQueue]);

  useEffect(() => () => {
    if (crossfadeTimerRef.current !== null) window.clearTimeout(crossfadeTimerRef.current);
    audioRefs.current.forEach((audio) => audio?.pause());
    void contextRef.current?.close();
  }, []);

  const contextValue = useMemo<PlayerContextValue>(() => ({
    current, queue, time, playing, volume, shuffle, repeat, smartEnabled, smartLoading, preferences,
    playList, playEntry, togglePlayback, stopPlayback, next: advance, previous, seek, setVolume, setShuffle, setRepeat,
    setSmartEnabled, requestSmartQueue, removeFromQueue, moveQueueItem, enqueue, updatePreferences, savePreferences,
    openQueue, setOpenQueue, error,
  }), [current, queue, time, playing, volume, shuffle, repeat, smartEnabled, smartLoading, preferences, playList,
    playEntry, togglePlayback, stopPlayback, advance, previous, seek, setVolume, setShuffle, requestSmartQueue, removeFromQueue, moveQueueItem,
    enqueue, updatePreferences, savePreferences, openQueue, error]);

  return (
    <PlayerContext.Provider value={contextValue}>
      {children}
      <audio ref={(node) => { audioRefs.current[0] = node; }} preload="auto" onTimeUpdate={() => onTimeUpdate(0)} onEnded={() => { if (activeSlotRef.current === 0) advance(); }} onError={() => onAudioError(0)} onPlay={() => { if (activeSlotRef.current === 0) { playingRef.current = true; setPlaying(true); } }} onPause={() => { if (activeSlotRef.current === 0 && !crossfadingRef.current) { playingRef.current = false; setPlaying(false); } }} />
      <audio ref={(node) => { audioRefs.current[1] = node; }} preload="auto" onTimeUpdate={() => onTimeUpdate(1)} onEnded={() => { if (activeSlotRef.current === 1) advance(); }} onError={() => onAudioError(1)} onPlay={() => { if (activeSlotRef.current === 1) { playingRef.current = true; setPlaying(true); } }} onPause={() => { if (activeSlotRef.current === 1 && !crossfadingRef.current) { playingRef.current = false; setPlaying(false); } }} />
    </PlayerContext.Provider>
  );
}

export function usePlayer() {
  const context = useContext(PlayerContext);
  if (!context) throw new Error("usePlayer must be used inside PlayerProvider");
  return context;
}
