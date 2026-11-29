import { createFlatBands, dbToLinear } from "@/lib/eqBands";
import type { EqBand } from "@/types";

const FILTER_Q = 1.4;

type MediaGraph = {
  source: MediaElementAudioSourceNode;
  filters: BiquadFilterNode[];
  gain: GainNode;
};

let audioContext: AudioContext | null = null;
const graphs = new WeakMap<HTMLMediaElement, MediaGraph>();
const elementSources = new WeakMap<HTMLMediaElement, MediaElementAudioSourceNode>();
const normalizationGains = new WeakMap<HTMLMediaElement, number>();
let shouldKeepAudioContextRunning: (() => boolean) | null = null;
let keepAliveInstalled = false;

export function setNormalizationGain(media: HTMLMediaElement, gainDb: number | null | undefined): void {
  normalizationGains.set(media, typeof gainDb === "number" && Number.isFinite(gainDb)
    ? dbToLinear(Math.min(gainDb, 0))
    : 1);
}

function playbackVolume(media: HTMLMediaElement, volume: number, preampDb = 0): number {
  const output = Math.max(0, Math.min(1, volume * dbToLinear(preampDb)));
  return output * (normalizationGains.get(media) ?? 1);
}

export function setDirectPlaybackVolume(media: HTMLMediaElement, volume: number): void {
  if (!graphs.has(media)) media.volume = playbackVolume(media, volume);
}

function getContext(): AudioContext {
  if (!audioContext) {
    audioContext = new AudioContext();
    audioContext.addEventListener("statechange", () => {
      if (audioContext?.state === "suspended" && shouldKeepAudioContextRunning?.()) {
        void ensureEqAudioContextRunning();
      }
    });
  }
  return audioContext;
}

async function resumeContext(): Promise<void> {
  const context = getContext();
  if (context.state === "suspended") {
    await context.resume();
  }
}

/** Resume the EQ AudioContext if the browser suspended it (common in background tabs). */
export async function ensureEqAudioContextRunning(): Promise<void> {
  if (!audioContext) return;
  if (audioContext.state !== "suspended") return;
  try {
    await audioContext.resume();
  } catch {
    /* resume may fail without a user gesture; retry on visibility/focus */
  }
}

/**
 * Keep EQ audio alive when the tab is backgrounded. Browsers often suspend
 * AudioContext while leaving HTMLMediaElement "playing", which silences EQ output.
 */
export function installEqAudioContextKeepAlive(shouldResume: () => boolean): void {
  shouldKeepAudioContextRunning = shouldResume;
  if (typeof window === "undefined" || keepAliveInstalled) return;
  keepAliveInstalled = true;

  const tryResume = () => {
    if (!shouldKeepAudioContextRunning?.()) return;
    void ensureEqAudioContextRunning();
  };

  document.addEventListener("visibilitychange", tryResume);
  window.addEventListener("pageshow", tryResume);
  window.addEventListener("focus", tryResume);
}

function getOrCreateSource(media: HTMLMediaElement): MediaElementAudioSourceNode {
  const existing = elementSources.get(media);
  if (existing) return existing;

  const source = getContext().createMediaElementSource(media);
  elementSources.set(media, source);
  return source;
}

function wireGraph(graph: MediaGraph): void {
  const context = getContext();
  graph.source.connect(graph.filters[0]!);
  for (let index = 0; index < graph.filters.length - 1; index += 1) {
    graph.filters[index]!.connect(graph.filters[index + 1]!);
  }
  graph.filters[graph.filters.length - 1]!.connect(graph.gain);
  graph.gain.connect(context.destination);
}

function createGraph(media: HTMLMediaElement): MediaGraph {
  const context = getContext();
  const source = getOrCreateSource(media);
  const filters = Array.from({ length: 10 }, () => {
    const filter = context.createBiquadFilter();
    filter.type = "peaking";
    filter.Q.value = FILTER_Q;
    return filter;
  });
  const gain = context.createGain();
  const graph = { source, filters, gain };
  wireGraph(graph);
  return graph;
}

export function disconnectEq(media: HTMLMediaElement | null): void {
  if (!media) return;
  const graph = graphs.get(media);
  if (!graph) return;

  try {
    graph.source.disconnect();
    for (const filter of graph.filters) {
      filter.disconnect();
    }
    graph.gain.disconnect();
  } catch {
    /* already disconnected */
  }

  graphs.delete(media);
  media.volume = 1;
}

export async function connectEq(
  media: HTMLMediaElement,
  volume: number,
  bands: EqBand[],
  preampDb: number,
  enabled: boolean,
): Promise<void> {
  let graph = graphs.get(media);
  if (!enabled && !graph) {
    media.volume = playbackVolume(media, volume);
    return;
  }

  await resumeContext();
  graph = graphs.get(media);
  if (!graph) {
    graph = createGraph(media);
    graphs.set(media, graph);
  }

  media.volume = 1;

  const effectiveBands = enabled ? bands : createFlatBands();
  const effectivePreamp = enabled ? preampDb : 0;

  graph.filters.forEach((filter, index) => {
    const band = effectiveBands[index];
    if (!band) return;
    filter.frequency.value = band.freq;
    filter.gain.value = band.gainDb;
  });

  graph.gain.gain.value = playbackVolume(media, volume, effectivePreamp);
}

export async function setEqVolume(media: HTMLMediaElement | null, volume: number, preampDb: number): Promise<void> {
  if (!media) return;
  const graph = graphs.get(media);
  if (!graph) {
    media.volume = playbackVolume(media, volume);
    return;
  }
  graph.gain.gain.value = playbackVolume(media, volume, preampDb);
}

export function disposeEqContext(): void {
  if (!audioContext) return;
  void audioContext.close();
  audioContext = null;
}
