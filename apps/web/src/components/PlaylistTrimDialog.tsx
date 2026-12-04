import { X } from "lucide-react";
import { useEffect, useRef, useState } from "react";
import { Button } from "@/components/ui/Button";
import { IconButton } from "@/components/ui/IconButton";
import { Input } from "@/components/ui/Input";
import { api } from "@/lib/api";
import { getApiUrl } from "@/lib/settings";
import { usePlayerStore } from "@/stores/playerStore";
import type { AudioTrimEditor } from "@/types";

const seconds = (cs: number) => (cs / 100).toFixed(2);
function centiseconds(value: string) {
  return /^\d+(?:\.\d{0,2})?$/.test(value) || /^\.\d{1,2}$/.test(value)
    ? Math.round(Number(value) * 100)
    : NaN;
}

export function PlaylistTrimDialog({ playlistId, trackId, videoId, title, onClose }: {
  playlistId: number; trackId: number; videoId: string; title: string; onClose: () => void;
}) {
  const dialog = useRef<HTMLDialogElement>(null);
  const original = useRef<HTMLAudioElement>(null);
  const saved = useRef<HTMLAudioElement>(null);
  const previewEnd = useRef<number | null>(null);
  const previewFrame = useRef(0);
  const [editor, setEditor] = useState<AudioTrimEditor | null>(null);
  const [start, setStart] = useState("");
  const [end, setEnd] = useState("");
  const [busy, setBusy] = useState(true);
  const [error, setError] = useState("");
  const [status, setStatus] = useState("");
  const [attempt, setAttempt] = useState(0);

  function apply(result: AudioTrimEditor) {
    setEditor(result);
    setStart(seconds(result.trim?.start_cs ?? 0));
    setEnd(seconds(result.trim?.end_cs ?? result.duration_cs));
  }

  useEffect(() => {
    dialog.current?.showModal();
    return () => cancelAnimationFrame(previewFrame.current);
  }, []);

  useEffect(() => {
    const controller = new AbortController();
    setBusy(true);
    setError("");
    void api.editPlaylistTrim(playlistId, trackId, "prepare", { expected_video_id: videoId }, controller.signal)
      .then(result => { if (!controller.signal.aborted) apply(result); })
      .catch(err => { if (!controller.signal.aborted) setError(err instanceof Error ? err.message : "Could not prepare the recording"); })
      .finally(() => { if (!controller.signal.aborted) setBusy(false); });
    return () => controller.abort();
  }, [playlistId, trackId, videoId, attempt]);

  const startCs = centiseconds(start);
  const endCs = centiseconds(end);
  const duration = editor?.duration_cs ?? 0;
  const valid = startCs >= 0 && startCs < endCs && endCs <= duration;
  const dirty = startCs !== (editor?.trim?.start_cs ?? 0) || endCs !== (editor?.trim?.end_cs ?? duration);

  const stopPreview = () => {
    cancelAnimationFrame(previewFrame.current);
    previewEnd.current = null;
    original.current?.pause();
    saved.current?.pause();
  };

  const preview = async () => {
    const audio = original.current;
    if (!audio || !valid) return;
    stopPreview();
    setError("");
    try {
      audio.currentTime = startCs / 100;
      previewEnd.current = endCs / 100;
      await audio.play();
      const tick = () => {
        if (audio.paused || previewEnd.current == null) return;
        if (audio.currentTime >= previewEnd.current) {
          stopPreview();
          return;
        }
        previewFrame.current = requestAnimationFrame(tick);
      };
      previewFrame.current = requestAnimationFrame(tick);
    } catch {
      stopPreview();
      setError("Could not play the trim preview");
    }
  };

  const submit = async (action: "save" | "reset") => {
    if (!editor) return;
    stopPreview();
    setBusy(true);
    setError("");
    setStatus("");
    try {
      const result = await api.editPlaylistTrim(playlistId, trackId, action, {
        expected_video_id: videoId, expected_revision: editor.trim?.revision ?? null,
        ...(action === "save" ? { start_cs: startCs, end_cs: endCs } : {}),
      });
      apply(result);
      setStatus(action === "save" ? "Trim saved as the default." : "Original restored as the default.");
    } catch (err) {
      setError(err instanceof Error ? err.message : "Could not save changes");
    } finally {
      setBusy(false);
    }
  };

  return (
    <dialog ref={dialog} aria-labelledby="trim-title" onCancel={event => { event.preventDefault(); if (!busy || !editor) onClose(); }}
      className="fixed inset-x-0 bottom-0 top-auto m-0 max-h-[92dvh] w-full max-w-none overflow-y-auto rounded-t-2xl border border-border bg-elevated p-4 text-text shadow-elevated backdrop:bg-black/70 sm:inset-0 sm:m-auto sm:max-w-lg sm:rounded-2xl sm:p-5">
      <div className="flex items-center justify-between gap-3">
        <h2 id="trim-title" className="m-0 text-lg font-bold">Trim recording</h2>
        <IconButton label="Close" disabled={busy && !!editor} onClick={onClose}><X className="size-5" /></IconButton>
      </div>
      <p className="my-1 break-words font-medium">{title}</p>
      <p className="mb-3 text-sm text-text-secondary">The trim applies everywhere this recording plays. You can preview or restore the original here.</p>
      {busy && !editor && <p role="status">Preparing the original recording…</p>}
      {error && <p role="alert" className="text-danger-fg">{error}</p>}
      {status && <p role="status" className="text-accent">{status}</p>}
      {!busy && !editor && <Button onClick={() => setAttempt(attempt + 1)}>Retry</Button>}
      {editor && (
        <div className="space-y-3">
          <fieldset disabled={busy} className="space-y-2">
            <legend className="text-sm text-text-secondary">Keep audio between these times ({seconds(duration)} s original)</legend>
            {([{ label: "Start", value: start, set: setStart, cs: startCs },
              { label: "End", value: end, set: setEnd, cs: endCs }]).map(({ label, value, set, cs }) => (
              <div key={label} className="grid grid-cols-[1fr_6rem] items-center gap-x-3">
                <label htmlFor={`trim-${label}`} className="col-span-2 text-sm font-medium">{label} time (seconds)</label>
                <input type="range" aria-label={`${label} slider`} aria-valuetext={`${seconds(Number.isFinite(cs) ? cs : 0)} seconds`}
                  min={0} max={duration} step={1} value={Number.isFinite(cs) ? cs : 0}
                  className="h-10 w-full accent-[var(--color-accent)]"
                  onChange={event => {
                    const position = Number(event.target.value);
                    const bounded = label === "Start"
                      ? Math.min(position, Math.max(0, (Number.isFinite(endCs) ? endCs : duration) - 1))
                      : Math.max(position, Math.min(duration, (Number.isFinite(startCs) ? startCs : 0) + 1));
                    set(seconds(bounded));
                  }} />
                <Input id={`trim-${label}`} inputMode="decimal" className="text-base tabular-nums" value={value}
                  onBlur={() => { if (Number.isFinite(cs)) set(seconds(cs)); }}
                  onChange={event => set(event.target.value.replace(",", "."))} />
              </div>
            ))}
            {!valid && <p className="m-0 text-sm text-danger-fg">Enter a start before the end, using up to two decimal places.</p>}
          </fieldset>
          <div className="space-y-1">
            <div className="flex flex-wrap items-center justify-between gap-2">
              <span className="text-sm font-medium">Original recording</span>
              <Button size="sm" variant="secondary" disabled={!valid || busy} onClick={() => void preview()}>Preview selection</Button>
            </div>
            <audio ref={original} aria-label="Original recording" controls preload="metadata" className="w-full"
              onPlay={() => { usePlayerStore.getState().media?.pause(); saved.current?.pause(); }}
              onPause={() => { previewEnd.current = null; }}
              onTimeUpdate={event => {
                if (previewEnd.current != null && event.currentTarget.currentTime >= previewEnd.current) stopPreview();
              }}
              src={`${getApiUrl()}${editor.original_audio_url}`} />
          </div>
          {editor.trim_audio_url && <div className="space-y-1">
            <span className="text-sm font-medium">Saved trim</span>
            <audio ref={saved} aria-label="Saved trim" controls preload="none" className="w-full"
              onPlay={() => { usePlayerStore.getState().media?.pause(); original.current?.pause(); }}
              src={`${getApiUrl()}${editor.trim_audio_url}`} />
          </div>}
          <div className="flex flex-wrap justify-end gap-2 pt-2">
            {editor.trim && <Button variant="secondary" disabled={busy} onClick={() => void submit("reset")}>Restore original</Button>}
            <Button disabled={!valid || !dirty || busy} onClick={() => void submit("save")}>{busy ? "Applying…" : "Save trim"}</Button>
          </div>
        </div>
      )}
    </dialog>
  );
}
