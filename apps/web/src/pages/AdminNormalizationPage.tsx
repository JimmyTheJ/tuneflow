import { useEffect, useState, type FormEvent } from "react";
import { Link } from "react-router-dom";
import { Button } from "@/components/ui/Button";
import { Card } from "@/components/ui/Card";
import { Input } from "@/components/ui/Input";
import { api } from "@/lib/api";
import { useAuthStore } from "@/stores/authStore";
import type { NormalizationSettings } from "@/types";

export function AdminNormalizationPage() {
  const isAdmin = useAuthStore((state) => state.user?.is_root_admin === true);
  const [settings, setSettings] = useState<NormalizationSettings | null>(null);
  const [target, setTarget] = useState("");
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState("");
  const [saved, setSaved] = useState(false);

  useEffect(() => {
    if (!isAdmin) return;
    let active = true;
    void api.getNormalizationSettings().then((result) => {
      if (!active) return;
      setSettings(result);
      setTarget(String(result.target_lufs));
    }).catch((err: Error) => {
      if (active) setError(err.message);
    });
    return () => { active = false; };
  }, [isAdmin]);

  async function save(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!settings || saving) return;
    setSaving(true);
    setError("");
    setSaved(false);
    try {
      const result = await api.updateNormalizationSettings({
        enabled: settings.enabled,
        target_lufs: Number(target),
      });
      setSettings(result);
      setTarget(String(result.target_lufs));
      setSaved(true);
    } catch (err) {
      setError(err instanceof Error ? err.message : "Could not save volume normalization");
    } finally {
      setSaving(false);
    }
  }

  return (
    <div className="page">
      <Link to="/settings" className="accent">Back to settings</Link>
      <h1>Volume normalization</h1>
      {!isAdmin ? <p className="muted">System administrator access required.</p> : (
        <Card>
          <p className="muted">
            Turn down loud tracks during playback to reduce volume swings for everyone on this server.
            TuneFlow uses Jellyfin loudness metadata and measures completed YouTube audio in the server cache.
          </p>
          {error && <p role="alert" className="error">{error}</p>}
          {settings ? (
            <form onSubmit={(event) => void save(event)} className="grid gap-4">
              <label className="flex items-center gap-2">
                <input type="checkbox" checked={settings.enabled} disabled={saving}
                  onChange={(event) => {
                    setSettings({ ...settings, enabled: event.target.checked });
                    setSaved(false);
                  }} />
                Normalize playback volume
              </label>
              <label className="grid max-w-xs gap-1">
                Target loudness (LUFS)
                <Input type="number" min={-30} max={-10} step="any" required value={target}
                  disabled={saving} onChange={(event) => {
                    setTarget(event.target.value);
                    setSaved(false);
                  }} />
              </label>
              <div>
                <Button type="submit" disabled={saving}>{saving ? "Saving…" : "Save"}</Button>
                {saved && <span role="status" className="ml-3">Saved</span>}
              </div>
            </form>
          ) : !error && <p role="status">Loading…</p>}
        </Card>
      )}
    </div>
  );
}
