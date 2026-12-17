import { create } from "zustand";
import { api } from "@/lib/api";
import {
  isSessionTrack, sessionTrack, setFamilySessionControls, setFamilySessionDisconnect,
  type FamilySession, type SessionCommand, type SessionPlayback,
} from "@/lib/familySessionCommands";
import { ApiError } from "@/lib/retry";
import { useAuthStore } from "./authStore";
import { getQueueView, usePlayerStore } from "./playerStore";

type State = {
  session: FamilySession | null;
  hosting: boolean;
  listening: boolean;
  error: string | null;
  busy: boolean;
  start: () => Promise<void>;
  join: (id: string) => Promise<void>;
  leave: () => Promise<void>;
  listenHere: () => void;
  control: (command: SessionCommand) => void;
};

let connection: AbortController | undefined;
let pollTimer: number | undefined;
let commandChain = Promise.resolve();

function snapshot(): SessionPlayback {
  const state = usePlayerStore.getState();
  return {
    current: state.current && isSessionTrack(state.current) ? sessionTrack(state.current) : null,
    upcoming: getQueueView(state).slice(1).filter(({ track }) => isSessionTrack(track)).slice(0, 2000).map(({ track }) => sessionTrack(track)),
    playing: state.isPlaying,
    loading: state.isLoading,
    position_sec: state.positionSec,
    duration_sec: state.durationSec,
    error: state.error?.slice(0, 250) ?? null,
  };
}

function applyHostControl(command: SessionCommand) {
  const player = usePlayerStore.getState();
  switch (command.action) {
    case "play": void player.playTrack(command.track, command.queue, { ordered: true }); break;
    case "add": player.addToQueue(command.track); break;
    case "play_at": {
      const entry = getQueueView(player).slice(1).filter(({ track }) => isSessionTrack(track))[command.index];
      if (entry?.track.video_id === command.video_id) void player.playQueueIndex(entry.queueIndex);
      break;
    }
    case "toggle": player.togglePlayback(); break;
    case "seek": player.seek(command.seconds); break;
    case "next":
      if (getQueueView(player).length <= 1 && player.repeatMode === "none") player.media?.pause();
      else void player.playNext();
      break;
    case "previous": void player.playPrevious(); break;
    case "shuffle": player.toggleShuffle(); break;
    case "repeat": player.cycleRepeatMode(); break;
  }
}

function updateLocalAudio(session: FamilySession, retry = false) {
  const playback = session.playback;
  const age = Math.max(0, (session.server_time_ms - session.updated_at_ms) / 1000);
  const playing = playback.playing && age < 5;
  const player = usePlayerStore.getState();
  const track = playback.current;
  if (!track) {
    if (player.current) player.stop();
    return;
  }
  const position = playback.position_sec + (playing ? age : 0);
  const target = playback.duration_sec > 0
    ? Math.min(position, Math.max(0, playback.duration_sec - 0.1))
    : position;
  if (track.video_id !== player.current?.video_id || (retry && player.error)) {
    void player.playTrack(track, [track], { fromNavigation: true, resumeSec: target, followSession: true });
    return;
  }
  const media = player.media;
  if (!media) return;
  if (Math.abs(media.currentTime - target) > 1.5) media.currentTime = target;
  if (!playing) media.pause();
  else if (media.paused && !media.ended) {
    if (player.error) return;
    void media.play().catch(() => {
      usePlayerStore.setState({ error: "Select Listen here to allow playback on this device." });
      media.pause();
    });
  }
}

function clearSession() {
  connection?.abort();
  connection = undefined;
  window.clearTimeout(pollTimer);
  commandChain = Promise.resolve();
  setFamilySessionControls();
  if (useFamilySessionStore.getState().listening) usePlayerStore.getState().stop();
  useFamilySessionStore.setState({ session: null, hosting: false, listening: false, busy: false });
}

function connect(session: FamilySession, hosting: boolean) {
  clearSession();
  const current = new AbortController();
  connection = current;
  const { setState, getState } = useFamilySessionStore;
  setState({ session, hosting, error: null });
  if (!hosting) {
    usePlayerStore.getState().stop();
    setFamilySessionControls(getState().control);
  }

  let after = 0;
  const poll = async () => {
    try {
      const next = hosting
        ? await api.listeningSessionHeartbeat(session.id, snapshot(), after, current.signal)
        : await api.listeningSession(session.id, current.signal);
      if (current.signal.aborted) return;
      setState((state) => ({
        session: next,
        error: !hosting && next.server_time_ms - next.updated_at_ms >= 5000
          ? "Waiting for the host’s player…"
          : ["Reconnecting to the listening session…", "Waiting for the host’s player…"].includes(state.error ?? "") ? null : state.error,
      }));
      if (hosting) {
        for (const { id, command } of next.commands) {
          applyHostControl(command);
          after = id;
        }
      } else if (getState().listening) updateLocalAudio(next);
    } catch (error) {
      if (current.signal.aborted) return;
      if (error instanceof ApiError && [401, 403, 404].includes(error.status)) {
        clearSession();
        setState({ error: "This listening session has ended or is unavailable." });
        return;
      }
      if (!hosting && getState().listening) usePlayerStore.getState().media?.pause();
      setState({ error: "Reconnecting to the listening session…" });
    }
    pollTimer = window.setTimeout(poll, 1000);
  };
  void poll();
}

export const useFamilySessionStore = create<State>((set, get) => ({
  session: null,
  hosting: false,
  listening: false,
  error: null,
  busy: false,

  start: async () => {
    const user = useAuthStore.getState().user;
    if (!user || get().busy || get().session) return;
    set({ busy: true, error: null });
    try {
      const playback = snapshot();
      const { id } = await api.startListeningSession(playback);
      if (user.id === useAuthStore.getState().user?.id) {
        connect({ id, host_id: user.id, host_name: user.display_name, members: [], playback, commands: [], updated_at_ms: Date.now(), server_time_ms: Date.now() }, true);
      }
    } catch (error) {
      set({ error: (error as Error).message });
    } finally {
      set({ busy: false });
    }
  },

  join: async (id) => {
    const userId = useAuthStore.getState().user?.id;
    if (!userId || get().busy || get().session) return;
    set({ busy: true, error: null });
    try {
      const session = await api.joinListeningSession(id);
      if (userId === useAuthStore.getState().user?.id) connect(session, false);
    } catch (error) {
      set({ error: (error as Error).message });
    } finally {
      set({ busy: false });
    }
  },

  leave: async () => {
    const { session, busy } = get();
    if (!session || busy) return;
    set({ busy: true });
    try {
      await api.leaveListeningSession(session.id);
      clearSession();
    } catch (error) {
      if (error instanceof ApiError && error.status === 404) clearSession();
      else set({ error: (error as Error).message });
    } finally {
      set({ busy: false });
    }
  },

  listenHere: () => {
    const { session, listening, hosting } = get();
    if (!session || hosting) return;
    if (listening) {
      usePlayerStore.getState().stop();
      set({ listening: false });
    } else {
      set({ listening: true });
      updateLocalAudio(session, true);
    }
  },

  control: (command) => {
    const { session, hosting } = get();
    const signal = connection?.signal;
    if (!session || !signal) return;
    if (hosting) {
      applyHostControl(command);
      return;
    }
    commandChain = commandChain.then(async () => {
      if (signal.aborted) return;
      try {
        await api.listeningSessionCommand(session.id, command, signal);
        set({ error: null });
      } catch (error) {
        if (!signal.aborted) set({ error: (error as Error).message });
      }
    });
  },
}));

useAuthStore.subscribe((state, previous) => {
  if (state.user?.id !== previous.user?.id) {
    clearSession();
    useFamilySessionStore.setState({ error: null });
  }
});

function disconnect() {
  const { session } = useFamilySessionStore.getState();
  if (session) void api.leaveListeningSession(session.id, true).catch(() => {});
  clearSession();
}

setFamilySessionDisconnect(disconnect);
window.addEventListener("pagehide", (event) => {
  if (!event.persisted) disconnect();
});
