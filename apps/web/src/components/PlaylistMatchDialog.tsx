import { Check, Search, X } from "lucide-react";
import { useEffect, useRef, useState } from "react";
import { TrackThumb } from "@/components/TrackThumb";
import { Button } from "@/components/ui/Button";
import { IconButton } from "@/components/ui/IconButton";
import { Input } from "@/components/ui/Input";
import { api } from "@/lib/api";
import { formatTime } from "@/lib/time";
import type { PlaylistTrack, Track } from "@/types";

export function PlaylistMatchDialog({ playlistId, track, onClose, onLinked }: {
  playlistId: number; track: PlaylistTrack; onClose: () => void; onLinked: () => Promise<void>;
}) {
  const dialog = useRef<HTMLDialogElement>(null);
  useEffect(() => { dialog.current?.showModal(); }, []);
  const initialQuery = [track.source_artist ?? track.artist, track.source_title ?? track.title].filter(Boolean).join(" ");
  const [query, setQuery] = useState(initialQuery);
  const [search, setSearch] = useState({ query: "" });
  const [results, setResults] = useState<Track[]>([]);
  const [selected, setSelected] = useState<Track | null>(null);
  const [loading, setLoading] = useState(true);
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [youtubeError, setYoutubeError] = useState(false);

  useEffect(() => {
    const controller = new AbortController();
    setLoading(true);
    setResults([]);
    setSelected(null);
    setError(null);
    setYoutubeError(false);
    void api.playlistAlternatives(playlistId, track.id, search.query, controller.signal)
      .then(page => {
        if (controller.signal.aborted) return;
        setResults(page.tracks);
        setYoutubeError(Boolean(page.youtube_error));
      })
      .catch(err => { if (!controller.signal.aborted) setError(err instanceof Error ? err.message : "Search failed"); })
      .finally(() => { if (!controller.signal.aborted) setLoading(false); });
    return () => controller.abort();
  }, [playlistId, track.id, search]);

  const link = async () => {
    if (!selected) return;
    setSaving(true);
    setError(null);
    try {
      await api.linkPlaylistTrack(playlistId, track.id, selected, track.video_id ?? null);
      await onLinked();
      onClose();
    } catch (err) {
      setError(err instanceof Error ? err.message : "Could not replace recording");
    } finally {
      setSaving(false);
    }
  };

  return (
    <dialog ref={dialog} aria-labelledby="match-title"
      onCancel={event => { event.preventDefault(); if (!saving) onClose(); }}
      className="fixed inset-x-0 bottom-0 top-auto m-0 max-h-[92dvh] w-full max-w-none overflow-hidden rounded-t-2xl border border-border bg-elevated p-0 text-text shadow-elevated backdrop:bg-black/70 sm:inset-0 sm:m-auto sm:w-[calc(100%-2rem)] sm:max-w-lg sm:rounded-2xl">
      <div className="flex max-h-[91dvh] flex-col">
        <div className="shrink-0 space-y-2 px-4 pt-3 sm:px-5">
          <div className="flex items-center justify-between gap-2">
            <h2 id="match-title" className="m-0 text-lg font-bold">{track.video_id ? "Replace recording" : "Choose a recording"}</h2>
            <IconButton label="Close" disabled={saving} onClick={onClose}><X className="size-5" /></IconButton>
          </div>
          <div className="flex items-center gap-3">
            {track.video_id && <TrackThumb videoId={track.video_id} className="size-10 shrink-0 rounded-md" />}
            <div className="min-w-0">
              <div className="truncate text-sm font-medium">{track.title}</div>
              {track.artist && <div className="truncate text-xs text-text-secondary">{track.artist}</div>}
            </div>
          </div>
          <form className="flex gap-2" onSubmit={event => {
            event.preventDefault();
            if (query.trim()) setSearch({ query: query.trim() === initialQuery ? "" : query.trim() });
          }}>
            <Input aria-label="Artist and song" className="min-w-0 flex-1 text-base" value={query}
              onChange={event => setQuery(event.target.value)} disabled={saving} />
            <Button type="submit" disabled={saving || !query.trim()} className="gap-2">
              <Search className="size-4" aria-hidden="true" /> Search
            </Button>
          </form>
          {youtubeError && <p className="m-0 text-sm text-text-secondary">YouTube search is unavailable. Try searching again.</p>}
          {error && <p role="alert" className="m-0 text-sm text-danger-fg">{error}</p>}
        </div>
        <div className="mt-3 min-h-0 flex-1 space-y-1 overflow-y-auto overscroll-contain px-4 pb-2 sm:px-5" aria-busy={loading}>
          {loading ? <p role="status">Searching…</p> : results.length === 0 ? <p>No recordings found. Try a different search.</p> : results.map(candidate => (
            <button key={candidate.video_id} type="button" disabled={saving} aria-pressed={selected?.video_id === candidate.video_id}
              onClick={() => setSelected(candidate)}
              className="flex min-h-16 w-full items-center gap-3 rounded-lg border border-transparent p-2 text-left hover:bg-highlight aria-pressed:border-accent aria-pressed:bg-highlight">
              <TrackThumb videoId={candidate.video_id} className="size-12 shrink-0 rounded-md" />
              <span className="min-w-0 flex-1">
                <span className="block break-words font-medium">{candidate.source_title || candidate.title}</span>
                <span className="block break-words text-sm text-text-secondary">
                  {[candidate.video_id.startsWith("jf_") ? "Jellyfin" : "YouTube", candidate.artist,
                    candidate.album, candidate.duration_sec ? formatTime(candidate.duration_sec) : null].filter(Boolean).join(" · ")}
                </span>
              </span>
              {selected?.video_id === candidate.video_id && <Check className="size-5 shrink-0 text-accent" />}
            </button>
          ))}
        </div>
        <div className="shrink-0 border-t border-border px-4 pt-3 pb-[max(0.75rem,env(safe-area-inset-bottom))] sm:px-5">
          <Button className="w-full" disabled={!selected || saving || loading} onClick={() => void link()}>
            {saving ? "Saving…" : "Use selected recording"}
          </Button>
        </div>
      </div>
    </dialog>
  );
}
