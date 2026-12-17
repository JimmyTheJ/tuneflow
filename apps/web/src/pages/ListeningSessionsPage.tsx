import { useEffect, useState } from "react";
import { Button } from "@/components/ui/Button";
import { PlayerVolume } from "@/components/PlayerVolume";
import { formatTime } from "@/lib/time";
import { api } from "@/lib/api";
import type { SessionSummary } from "@/lib/familySessionCommands";
import { useAuthStore } from "@/stores/authStore";
import { useFamilySessionStore } from "@/stores/familySessionStore";
import { usePlayerStore } from "@/stores/playerStore";

export function ListeningSessionsPage() {
  const user = useAuthStore((state) => state.user);
  const { session, hosting, listening, busy, error, start, join, leave, listenHere, control } = useFamilySessionStore();
  const localAudioError = usePlayerStore((state) => state.error);
  const [sessions, setSessions] = useState<SessionSummary[]>([]);
  const [listError, setListError] = useState<string | null>(null);
  const [loading, setLoading] = useState(true);
  const sessionId = session?.id;
  const household = user?.household_id;

  useEffect(() => {
    if (sessionId || !household) return;
    let active = true;
    let timer: number | undefined;
    const refresh = async () => {
      try {
        const result = await api.listeningSessions();
        if (active) {
          setSessions(result);
          setListError(null);
        }
      } catch (error) {
        if (active) setListError((error as Error).message);
      } finally {
        if (active) {
          setLoading(false);
          timer = window.setTimeout(refresh, 4000);
        }
      }
    };
    void refresh();
    return () => {
      active = false;
      window.clearTimeout(timer);
    };
  }, [sessionId, household]);

  return (
    <section className="mx-auto max-w-3xl space-y-6">
      <h1 className="text-3xl font-bold">Listening sessions</h1>
      {(error || listError) && <p role="alert" className="text-danger-fg">{error || listError}</p>}
      {!household ? <p>Join a household to use listening sessions.</p> : session ? (
        <>
          <div className="space-y-3 rounded-xl border border-border bg-surface p-5">
            <h2 className="text-xl font-bold">{hosting ? "Your session" : session.host_name + "’s session"}</h2>
            <p className="text-sm text-text-secondary">
              {session.members.length ? "Joined: " + session.members.join(", ") : "Waiting for family members to join."}
            </p>
            <div className="flex flex-wrap gap-2">
              {!hosting && (
                <Button variant="secondary" onClick={listenHere}>{listening ? "Mute this device" : "Listen here"}</Button>
              )}
              <Button variant="danger" disabled={busy} onClick={() => void leave()}>
                {hosting ? "End session" : "Leave session"}
              </Button>
            </div>
            {listening && <PlayerVolume /> }
            {listening && localAudioError && <p role="status" className="text-sm text-danger-fg">{localAudioError}</p>}
          </div>
          <div className="space-y-3">
            <h2 className="text-xl font-bold">Now playing</h2>
            {session.playback.current ? (
              <>
                <p className="font-semibold">{session.playback.current.title}</p>
                {session.playback.current.artist && <p className="text-text-secondary">{session.playback.current.artist}</p>}
                {session.playback.loading && <p role="status">Buffering on the host…</p>}
                {session.playback.error && <p role="status" className="text-danger-fg">{session.playback.error}</p>}
                <div className="flex items-center gap-3 text-sm tabular-nums text-text-secondary">
                  <span>{formatTime(session.playback.position_sec)}</span>
                  <progress className="h-1.5 flex-1 accent-accent" aria-label="Track progress"
                    value={Math.min(session.playback.position_sec, session.playback.duration_sec || 1)}
                    max={session.playback.duration_sec || 1} />
                  <span>{formatTime(session.playback.duration_sec)}</span>
                </div>
                <div className="flex flex-wrap gap-2">
                  <Button variant="secondary" size="sm" onClick={() => control({ action: "previous" })}>Previous</Button>
                  <Button variant="secondary" size="sm" onClick={() => control({ action: "seek", seconds: Math.max(0, session.playback.position_sec - 10) })}>−10s</Button>
                  <Button size="sm" disabled={session.playback.loading} onClick={() => control({ action: "toggle" })}>
                    {session.playback.playing ? "Pause" : "Play"}
                  </Button>
                  <Button variant="secondary" size="sm" onClick={() => control({ action: "seek", seconds: Math.min(session.playback.position_sec + 10, session.playback.duration_sec || session.playback.position_sec + 10) })}>+10s</Button>
                  <Button variant="secondary" size="sm" onClick={() => control({ action: "next" })}>Next</Button>
                  <Button variant="secondary" size="sm" onClick={() => control({ action: "shuffle" })}>Shuffle</Button>
                  <Button variant="secondary" size="sm" onClick={() => control({ action: "repeat" })}>Change repeat mode</Button>
                </div>
              </>
            ) : <p className="text-text-secondary">Choose a track or playlist to start playing.</p>}
          </div>
          {session.playback.upcoming.length > 0 && (
            <div className="space-y-2">
              <h2 className="text-xl font-bold">Up next</h2>
              <ul className="divide-y divide-border">
                {session.playback.upcoming.map((track, index) => (
                  <li key={track.video_id + ":" + index}>
                    <button type="button" className="w-full rounded px-2 py-3 text-left hover:bg-highlight"
                      onClick={() => control({ action: "play_at", index, video_id: track.video_id })}>
                      <span className="block font-semibold">{track.title}</span>
                      {track.artist && <span className="block text-sm text-text-secondary">{track.artist}</span>}
                    </button>
                  </li>
                ))}
              </ul>
            </div>
          )}
        </>
      ) : (
        <>
          <p className="text-text-secondary">Start a session or join someone in your household. Everyone who joins can choose tracks and playlists.</p>
          <Button disabled={busy || sessions.some((entry) => entry.host_id === user.id)} onClick={() => void start()}>Start a session</Button>
          <div className="space-y-3">
            <h2 className="text-xl font-bold">Join a session</h2>
            {loading ? <p role="status">Loading sessions…</p> : sessions.length === 0 ? (
              <p className="text-text-secondary">Nobody in your household is hosting right now.</p>
            ) : sessions.map((entry) => (
              <div className="flex items-center justify-between gap-3 rounded-xl border border-border bg-surface p-4" key={entry.id}>
                <p className="font-semibold">{entry.host_id === user.id ? "Your session on another player" : entry.host_name + "’s session"}</p>
                {entry.host_id !== user.id && (
                  <Button variant="secondary" size="sm" disabled={busy} onClick={() => void join(entry.id)}>Join</Button>
                )}
              </div>
            ))}
          </div>
        </>
      )}
    </section>
  );
}
