import type { Track } from "@/types";

export type SessionTrack = Pick<Track, "video_id" | "title" | "artist" | "duration_sec">;

export type SessionCommand =
  | { action: "play"; track: SessionTrack; queue: SessionTrack[] }
  | { action: "add"; track: SessionTrack; next: boolean }
  | { action: "play_at"; index: number; video_id: string }
  | { action: "seek"; seconds: number }
  | { action: "toggle" | "next" | "previous" | "shuffle" | "repeat" };

export type SessionPlayback = {
  current: SessionTrack | null;
  upcoming: SessionTrack[];
  position_sec: number;
  duration_sec: number;
  playing: boolean;
  loading: boolean;
  error: string | null;
};

export type SessionSummary = { id: string; host_id: number; host_name: string };

export type FamilySession = SessionSummary & {
  members: string[];
  updated_at_ms: number;
  server_time_ms: number;
  playback: SessionPlayback;
  commands: { id: number; command: SessionCommand }[];
};

export function isSessionTrack(track: Track) {
  return /^(?:[A-Za-z0-9_-]{11}|jf_[a-fA-F0-9]{32})$/.test(track.video_id);
}

export function sessionTrack(track: Track): SessionTrack {
  return {
    video_id: track.video_id,
    title: track.title.slice(0, 250),
    artist: track.artist?.slice(0, 250),
    duration_sec: track.duration_sec,
  };
}

let disconnectSession: (() => void) | undefined;

export function setFamilySessionDisconnect(disconnect: () => void) {
  disconnectSession = disconnect;
}

export function disconnectFamilySession() {
  disconnectSession?.();
}

let sendCommand: ((command: SessionCommand) => void) | undefined;

export function setFamilySessionControls(send?: (command: SessionCommand) => void) {
  sendCommand = send;
}

export function isFamilySessionGuest() {
  return Boolean(sendCommand);
}

export function controlFamilySession(command: SessionCommand): boolean {
  if (!sendCommand) return false;
  sendCommand(command);
  return true;
}
