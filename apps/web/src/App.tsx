import { useEffect, useState } from "react";
import { BrowserRouter, Navigate, Route, Routes, useParams } from "react-router-dom";
import { Layout } from "@/components/Layout";
import { MiniPlayer } from "@/components/MiniPlayer";
import { api } from "@/lib/api";
import { useFamilySessionStore } from "@/stores/familySessionStore";
import { useAuthStore } from "@/stores/authStore";
import { usePlayerStore } from "@/stores/playerStore";
import { LoginPage, SetupPage } from "@/pages/AuthPages";
import { DiscoverPage } from "@/pages/DiscoverPage";
import { ArtistPage } from "@/pages/ArtistPage";
import { AlbumPage } from "@/pages/AlbumPage";
import { FamilyPage } from "@/pages/FamilyPage";
import { HouseholdsPage } from "@/pages/HouseholdsPage";
import { HomePage } from "@/pages/HomePage";
import { ListeningSessionsPage } from "@/pages/ListeningSessionsPage";
import { LibraryPage } from "@/pages/LibraryPage";
import { LibraryArtistPage, LibraryAlbumPage, LibraryLikedPage } from "@/pages/LibraryDetailPages";
import { ParentalPage } from "@/pages/ParentalPage";
import { PlayerPage } from "@/pages/PlayerPage";
import { PlaylistPage } from "@/pages/PlaylistPage";
import { SearchPage } from "@/pages/SearchPage";
import { AdminCachePage } from "@/pages/AdminCachePage";
import { AdminIntegrationsPage } from "@/pages/AdminIntegrationsPage";
import { AdminNormalizationPage } from "@/pages/AdminNormalizationPage";
import { DeletedUsersPage } from "@/pages/DeletedUsersPage";
import { DeletedPlaylistsPage } from "@/pages/DeletedPlaylistsPage";
import { SettingsPage } from "@/pages/SettingsPage";

function HouseholdEntryPage() {
  const { householdSlug } = useParams();
  const user = useAuthStore((s) => s.user);
  const isReady = useAuthStore((s) => s.isReady);

  if (!isReady) {
    return (
      <div className="grid min-h-screen place-items-center text-text-secondary">
        <div className="flex items-center gap-3">
          <span className="tf-spinner" aria-hidden="true" />
          Loading…
        </div>
      </div>
    );
  }

  if (!user) {
    return <Navigate to={`/h/${householdSlug}/login`} replace />;
  }

  return <Navigate to="/" replace />;
}

function Protected({ children }: { children: React.ReactNode }) {
  const user = useAuthStore((s) => s.user);
  const isReady = useAuthStore((s) => s.isReady);
  const [needsSetup, setNeedsSetup] = useState<boolean | null>(null);

  useEffect(() => {
    void api.setupStatus().then((s) => setNeedsSetup(s.needs_setup));
  }, []);

  if (!isReady || needsSetup === null) {
    return (
      <div className="grid min-h-screen place-items-center text-text-secondary">
        <div className="flex items-center gap-3">
          <span className="tf-spinner" aria-hidden="true" />
          Loading…
        </div>
      </div>
    );
  }
  if (needsSetup) return <Navigate to="/setup" replace />;
  if (!user) return <Navigate to="/login" replace />;
  return <>{children}</>;
}

function PlayerRoute() {
  const guest = useFamilySessionStore((state) => !!state.session && !state.hosting);
  return guest ? <Navigate to="/listening-sessions" replace /> : <PlayerPage />;
}

export function App() {
  const hydrate = useAuthStore((s) => s.hydrate);
  const isReady = useAuthStore((s) => s.isReady);

  useEffect(() => {
    void hydrate();
  }, [hydrate]);

  useEffect(() => {
    usePlayerStore.getState().recoverSession();
  }, []);

  if (!isReady) {
    return (
      <div className="grid min-h-screen place-items-center text-text-secondary">
        <div className="flex items-center gap-3">
          <span className="tf-spinner" aria-hidden="true" />
          Loading…
        </div>
      </div>
    );
  }

  return (
    <BrowserRouter>
      <Routes>
        <Route path="/login" element={<LoginPage />} />
        <Route path="/h/:householdSlug/login" element={<LoginPage />} />
        <Route path="/h/:householdSlug" element={<HouseholdEntryPage />} />
        <Route path="/setup" element={<SetupPage />} />
        <Route
          element={
            <Protected>
              <Layout />
            </Protected>
          }
        >
          <Route index element={<HomePage />} />
          <Route path="discover" element={<DiscoverPage />} />
          <Route path="search" element={<SearchPage />} />
          <Route path="library" element={<LibraryPage />} />
          <Route path="library/artist/:artist" element={<LibraryArtistPage />} />
          <Route path="library/album/:albumId" element={<LibraryAlbumPage />} />
          <Route path="library/liked" element={<LibraryLikedPage />} />
          <Route path="settings" element={<SettingsPage />} />
          <Route path="admin/households" element={<HouseholdsPage />} />
          <Route path="admin/cache" element={<AdminCachePage />} />
          <Route path="admin/integrations" element={<AdminIntegrationsPage />} />
          <Route path="admin/normalization" element={<AdminNormalizationPage />} />
          <Route path="admin/users/deleted" element={<DeletedUsersPage />} />
          <Route path="admin/playlists/deleted" element={<DeletedPlaylistsPage />} />
          <Route path="listening-sessions" element={<ListeningSessionsPage />} />
          <Route path="family" element={<FamilyPage />} />
          <Route path="parental" element={<ParentalPage />} />
          <Route path="playlist/:id" element={<PlaylistPage />} />
          <Route path="artist/:id" element={<ArtistPage />} />
          <Route path="album/:id" element={<AlbumPage />} />
          <Route path="player" element={<PlayerRoute />} />
        </Route>
        <Route path="*" element={<Navigate to="/" replace />} />
      </Routes>
      <MiniPlayer />
    </BrowserRouter>
  );
}
