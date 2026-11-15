import { useEffect, useRef, useState } from "react";
import { Button } from "@/components/ui/Button";
import { Input } from "@/components/ui/Input";
import { api } from "@/lib/api";
import type { PlaylistTrack, Track } from "@/types";

/** Link a recording without replacing the imported song's identity or position. */
export function PlaylistMatchDialog({ playlistId, track, onClose, onLinked }: {
  playlistId: number; track: PlaylistTrack; onClose: () => void; onLinked: () => Promise<void>;
}) {
  const dialog = useRef<HTMLDialogElement>(null);
  useEffect(() => { dialog.current?.showModal(); }, []);
  const [query, setQuery] = useState(`${track.source_artist ?? track.artist ?? ""} ${track.source_title ?? track.title}`.trim());
  const [source, setSource] = useState<"library" | "youtube">("library");
  const [search, setSearch] = useState({ query, source });
  const [results, setResults] = useState<Track[]>([]);
  const [loading, setLoading] = useState(false);
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState<string | null>(null);
  useEffect(() => {
    let active = true;
    setLoading(true); setResults([]); setError(null);
    const request = search.source === "library"
      ? api.libraryTracks({ q: search.query, limit: 20 })
      : api.search(search.query, { source: "youtube" }).then(page => page.groups.map(group => group.primary));
    void request.then(tracks => { if (active) setResults(tracks.filter(t => !t.blocked_reason)); })
      .catch(err => { if (active) setError(err instanceof Error ? err.message : "Search failed"); })
      .finally(() => { if (active) setLoading(false); });
    return () => { active = false; };
  }, [search]);
  const link = async (candidate: Track) => {
    setSaving(true); setError(null);
    try {
      await api.linkPlaylistTrack(playlistId, track.id, candidate);
      await onLinked(); onClose();
    } catch (err) { setError(err instanceof Error ? err.message : "Could not link recording"); }
    finally { setSaving(false); }
  };
  return <dialog ref={dialog} aria-labelledby="match-title" onCancel={event => { event.preventDefault(); if (!saving) onClose(); }} className="fixed inset-0 m-auto w-[calc(100%-2rem)] max-w-lg rounded-2xl border border-border bg-elevated p-6 text-text shadow-elevated backdrop:bg-black/70">
      <h2 id="match-title" className="text-xl font-bold">Choose a playable match</h2>
      <p className="my-3 text-sm text-text-secondary">Link a recording for “{track.title}”. The imported name and playlist position are preserved.</p>
      <form onSubmit={event => { event.preventDefault(); if (query.trim()) setSearch({ query: query.trim(), source }); }}>
        <Input aria-label="Artist and song" autoFocus value={query} onChange={event => setQuery(event.target.value)} disabled={saving} />
        <div className="my-3 flex items-center gap-3">
          <select aria-label="Recording source" value={source} onChange={event => setSource(event.target.value as typeof source)} disabled={saving} className="rounded bg-base p-2">
            <option value="library">Jellyfin library</option><option value="youtube">YouTube</option>
          </select>
          <Button type="submit" disabled={saving || !query.trim()}>Search</Button>
        </div>
      </form>
      {error && <p role="alert" className="text-danger-fg">{error}</p>}
      <div className="max-h-72 space-y-2 overflow-y-auto" aria-live="polite">
        {loading ? <p>Searching…</p> : results.length === 0 ? <p>No matches. Try another search or source.</p> : results.map(candidate =>
          <button key={candidate.video_id} disabled={saving} onClick={() => void link(candidate)} className="block w-full rounded-lg p-3 text-left hover:bg-highlight disabled:opacity-50">
            <span className="block font-medium">{candidate.title}</span><span className="text-sm text-text-secondary">{candidate.artist}{candidate.duration_sec ? ` · ${Math.floor(candidate.duration_sec / 60)}:${String(candidate.duration_sec % 60).padStart(2, "0")}` : ""}</span>
          </button>)}
      </div>
      <Button variant="secondary" className="mt-4" disabled={saving} onClick={onClose}>Close</Button>
  </dialog>;
}
