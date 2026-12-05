package com.spotifyanalytics.platform.analytics;

import com.spotifyanalytics.platform.spotify.SpotifySnapshot;
import org.springframework.stereotype.Service;
import java.time.Duration;
import java.time.LocalDate;
import java.time.Year;
import java.time.ZoneOffset;
import java.time.DayOfWeek;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Turns the raw Spotify data collected by {@code SpotifyClient} into the metrics
 * and story sections returned by {@code WrapResult}.
 *
 * {@code WrapController} is the entry point: it fetches a {@code SpotifySnapshot},
 * passes it here for in-memory analysis, and returns the result to the browser.
 * This service does not call Spotify or Redis itself; it only transforms the
 * snapshot and records when a metric cannot be calculated from the available data.
 */
@Service
public class AnalyticsService {
    /** Maximum gap accepted when estimating one consecutive listening interval. */
    public static final long LISTENING_GAP_TOLERANCE_MS = 30_000L;

    /**
     * Builds one complete Wrap from the long-term, short-term, artist, and
     * recently-played collections in the snapshot.
     */
    public WrapResult analyze(SpotifySnapshot snapshot) {
        // SpotifyClient creates the snapshot, but safe(...) keeps missing optional
        // collections from turning an incomplete Spotify response into an error.
        List<SpotifySnapshot.Track> longTracks = safe(snapshot.longTermTracks());
        List<SpotifySnapshot.Track> shortTracks = safe(snapshot.shortTermTracks());
        List<SpotifySnapshot.Artist> artists = safe(snapshot.longTermArtists());
        List<SpotifySnapshot.PlayedTrack> recent = deduplicateRecent(snapshot.recentlyPlayed());

        // The Wrap shows only the first five long-term tracks and artists.
        List<SpotifySnapshot.Track> topTracks = new ArrayList<>();
        for (int i = 0; i < longTracks.size() && i < 5; i = i + 1) {
            topTracks.add(longTracks.get(i));
        }

        List<SpotifySnapshot.Artist> topArtists = new ArrayList<>();
        for (int i = 0; i < artists.size() && i < 5; i = i + 1) {
            topArtists.add(artists.get(i));
        }

        // Count distinct IDs in the recent sample, rather than counting repeated plays.
        Set<String> uniqueTrackIds = new HashSet<>();
        Set<String> uniqueAlbumIds = new HashSet<>();

        for (SpotifySnapshot.PlayedTrack item : recent) {
            String trackId = id(item.track());
            if (trackId != null) {
                uniqueTrackIds.add(trackId);
            }

            String albumId = null;
            if (item.track() != null) {
                albumId = item.track().albumId();
            }
            if (albumId != null) {
                uniqueAlbumIds.add(albumId);
            }
        }

        // These metrics are estimates because Spotify gives us timestamps and track
        // durations, not a verified total of how long the user actually listened.
        WrapResult.Metric recentEstimatedTime = estimatedTime(recent);
        WrapResult.Metric yearEstimatedTime = estimatedYearListeningTime(recent, LocalDate.now(ZoneOffset.UTC));
        WrapResult.Metric uniqueTracksMetric = countMetric(
                uniqueTrackIds.size(),
                "tracks",
                "Unique tracks in the available recent sample."
        );
        WrapResult.Metric uniqueAlbumsMetric = countMetric(
                uniqueAlbumIds.size(),
                "albums",
                "Unique albums in the available recent sample."
        );

        // Each helper creates one section of the final object consumed by wrap.html.
        return new WrapResult(
                snapshot.profile(),
                topTracks,
                topArtists,
                recentEstimatedTime,
                yearEstimatedTime,
                uniqueTracksMetric,
                uniqueAlbumsMetric,
                genres(artists),
                hiddenGems(longTracks, shortTracks),
                listeningRoutine(recent),
                comfortArtist(recent),
                diversity(longTracks),
                tasteChanges(longTracks, shortTracks),
                replay(recent),
                "That's your Wrap for now! Keep listening, keep discovering, and tune in anytime for another Wrap."
        );
    }

    /** Wraps a count in the common metric shape used by the UI. */
    private WrapResult.Metric countMetric(int value, String unit, String note) {
        return new WrapResult.Metric((double) value, unit, true, note);
    }

    /** Finds the most common UTC hour and weekday in the recent listening sample. */
    private WrapResult.ListeningRoutine listeningRoutine(List<SpotifySnapshot.PlayedTrack> recent) {
        if (recent.isEmpty()) {
            return new WrapResult.ListeningRoutine(
                    null,
                    null,
                    false,
                    "No recent listening timestamps were available."
            );
        } else {
            // These maps are frequency tables: each timestamp contributes once to
            // its hour and once to its day.
            Map<Integer, Long> hours = new HashMap<>();
            Map<DayOfWeek, Long> days = new HashMap<>();

            for (SpotifySnapshot.PlayedTrack item : recent) {
                int itemHour = item.playedAt().atZone(ZoneOffset.UTC).getHour();
                if (hours.containsKey(itemHour)) {
                    hours.put(itemHour, hours.get(itemHour) + 1L);
                } else {
                    hours.put(itemHour, 1L);
                }

                DayOfWeek itemDay = item.playedAt().atZone(ZoneOffset.UTC).getDayOfWeek();
                if (days.containsKey(itemDay)) {
                    days.put(itemDay, days.get(itemDay) + 1L);
                } else {
                    days.put(itemDay, 1L);
                }
            }

            // When two values tie, choose the earlier hour/day so the result is stable.
            int bestHour = 0;
            long bestHourCount = -1L;
            for (Map.Entry<Integer, Long> entry : hours.entrySet()) {
                int currentHour = entry.getKey();
                long currentCount = entry.getValue();
                if (currentCount > bestHourCount || (currentCount == bestHourCount && currentHour < bestHour)) {
                    bestHour = currentHour;
                    bestHourCount = currentCount;
                }
            }

            DayOfWeek bestDay = null;
            long bestDayCount = -1L;
            for (Map.Entry<DayOfWeek, Long> entry : days.entrySet()) {
                DayOfWeek currentDay = entry.getKey();
                long currentCount = entry.getValue();
                if (bestDay == null || currentCount > bestDayCount || (currentCount == bestDayCount && currentDay.getValue() < bestDay.getValue())) {
                    bestDay = currentDay;
                    bestDayCount = currentCount;
                }
            }

            String time = java.time.LocalTime.of(bestHour, 0).format(DateTimeFormatter.ofPattern("h a", Locale.ENGLISH));
            String dayName = bestDay.getDisplayName(java.time.format.TextStyle.FULL, Locale.ENGLISH);
            String note = "Based on the timestamps in Spotify's recent listening sample, not your all-time listening history.";

            return new WrapResult.ListeningRoutine(time, dayName, true, note);
        }
    }

    /** Finds the artist that occupies the largest share of recent played tracks. */
    private WrapResult.ComfortArtist comfortArtist(List<SpotifySnapshot.PlayedTrack> recent) {
        Map<String, List<SpotifySnapshot.Artist>> artists = new HashMap<>();

        for (SpotifySnapshot.PlayedTrack item : recent) {
            SpotifySnapshot.Artist artist = null;
            if (item.track() != null) {
                artist = item.track().artist();
            }

            if (artist != null && (artist.id() != null || artist.name() != null)) {
                String key;
                if (artist.id() != null) {
                    key = artist.id();
                } else {
                    key = artist.name();
                }

                if (!artists.containsKey(key)) {
                    artists.put(key, new ArrayList<>());
                }
                artists.get(key).add(artist);
            }
        }

        if (artists.isEmpty()) {
            return new WrapResult.ComfortArtist(null, unavailable("percent", "No recent artist data was available."));
        } else {
            // Group size is the number of recent sample entries associated with an artist.
            List<SpotifySnapshot.Artist> most = new ArrayList<>();
            int total = 0;

            for (List<SpotifySnapshot.Artist> group : artists.values()) {
                total = total + group.size();
                if (group.size() > most.size()) {
                    most = group;
                }
            }

            double sharePercent = most.size() * 100.0 / total;
            WrapResult.Metric metric = new WrapResult.Metric(
                    sharePercent,
                    "percent",
                    true,
                    "Share of artists in Spotify's recent listening sample, not total lifetime plays."
            );

            return new WrapResult.ComfortArtist(most.get(0), metric);
        }
    }

    /**
     * Estimates listening time by connecting consecutive recent-play events.
     * A gap is accepted only when it fits inside the current track duration plus
     * a small tolerance, which filters out long breaks between listening sessions.
     */
    public WrapResult.Metric estimatedTime(List<SpotifySnapshot.PlayedTrack> events) {
        List<SpotifySnapshot.PlayedTrack> ordered = deduplicateRecent(events);

        if (ordered.size() < 2) {
            return unavailable("estimated milliseconds", "Insufficient recent events to estimate listening time.");
        } else {
            long total = 0L;

            // The timestamp of the next event is used as the observed end of the
            // current track. We cap it at the track duration to avoid over-counting.
            for (int i = 0; i < ordered.size() - 1; i = i + 1) {
                SpotifySnapshot.PlayedTrack current = ordered.get(i);
                SpotifySnapshot.PlayedTrack next = ordered.get(i + 1);

                if (current.track() == null || current.playedAt() == null || next.playedAt() == null || current.track().durationMs() <= 0) {
                    continue;
                }

                long gap = Duration.between(current.playedAt(), next.playedAt()).toMillis();
                if (gap > 0 && gap <= current.track().durationMs() + LISTENING_GAP_TOLERANCE_MS) {
                    long listened = Math.min(gap, current.track().durationMs());
                    total = total + listened;
                }
            }

            if (total == 0L) {
                return unavailable("estimated milliseconds", "No plausible consecutive listening interval was available.");
            } else {
                return new WrapResult.Metric(
                        (double) total,
                        "estimated milliseconds",
                        true,
                        "Estimated from the recent sample; Spotify does not provide actual listened milliseconds."
                );
            }
        }
    }

    /**
     * Annualizes the recent sample carefully: first estimate each usable day's time,
     * then average those days, then project that average through the early-December Wrap date.
     */
    public WrapResult.Metric estimatedYearListeningTime(List<SpotifySnapshot.PlayedTrack> events, LocalDate today) {
        List<SpotifySnapshot.PlayedTrack> ordered = deduplicateRecent(events);
        Map<LocalDate, Long> dailyMilliseconds = new HashMap<>();

        // Store listening estimates by UTC calendar day so one unusually active
        // day does not get treated as the user's typical daily amount.
        for (int i = 0; i < ordered.size() - 1; i = i + 1) {
            SpotifySnapshot.PlayedTrack current = ordered.get(i);
            SpotifySnapshot.PlayedTrack next = ordered.get(i + 1);

            if (current.track() == null || current.playedAt() == null || next.playedAt() == null || current.track().durationMs() <= 0) {
                continue;
            }

            long gap = Duration.between(current.playedAt(), next.playedAt()).toMillis();

            if (gap > 0 && gap <= current.track().durationMs() + LISTENING_GAP_TOLERANCE_MS) {
                long listened = Math.min(gap, current.track().durationMs());
                LocalDate day = current.playedAt().atZone(ZoneOffset.UTC).toLocalDate();

                if (dailyMilliseconds.containsKey(day)) {
                    long existingMs = dailyMilliseconds.get(day);
                    dailyMilliseconds.put(day, existingMs + listened);
                } else {
                    dailyMilliseconds.put(day, listened);
                }
            }
        }

        if (dailyMilliseconds.isEmpty()) {
            return unavailable("estimated milliseconds", "Insufficient day-level data to annualize the recent estimate.");
        } else {
            long totalMs = 0L;
            for (long ms : dailyMilliseconds.values()) {
                totalMs = totalMs + ms;
            }

            // Project the average observed day across the part of the year the Wrap
            // represents, instead of pretending the short sample is a full year.
            double averageMs = (double) totalMs / dailyMilliseconds.size();
            long dailyAverage = Math.round(averageMs);

            LocalDate yearStart = LocalDate.of(today.getYear(), 1, 1);
            LocalDate plannedWrapDate = LocalDate.of(today.getYear(), 12, 1);
            long daysThroughWrap = ChronoUnit.DAYS.between(yearStart, plannedWrapDate) + 1;

            if (today.isAfter(plannedWrapDate)) {
                daysThroughWrap = Year.of(today.getYear()).length();
            }

            long projected = dailyAverage * daysThroughWrap;
            String description = "Annualized estimate from "
                    + dailyMilliseconds.size()
                    + " observed day(s), projected through the early-December Wrap date. Spotify does not provide verified yearly listening time.";

            return new WrapResult.Metric((double) projected, "estimated milliseconds", true, description);
        }
    }

    /** Counts each genre once per artist, then returns the five most common genres. */
    private List<WrapResult.GenreCount> genres(List<SpotifySnapshot.Artist> artists) {
        Map<String, Integer> counts = new HashMap<>();
        for (SpotifySnapshot.Artist artist : artists) new HashSet<>(safe(artist.genres())).forEach(g -> { if (g != null && !g.isBlank()) counts.merge(g, 1, Integer::sum); });
        return counts.entrySet().stream().sorted(Map.Entry.<String,Integer>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey())).limit(5).map(e -> new WrapResult.GenreCount(e.getKey(), e.getValue())).toList();
    }

    /** Returns long-term tracks that are absent from the user's short-term top tracks. */
    private List<SpotifySnapshot.Track> hiddenGems(List<SpotifySnapshot.Track> longTracks, List<SpotifySnapshot.Track> shortTracks) {
        Set<String> current = shortTracks.stream().map(this::id).filter(Objects::nonNull).collect(Collectors.toSet());
        return longTracks.stream().filter(t -> id(t) != null && !current.contains(id(t))).limit(5).toList();
    }

    /**
     * Measures how evenly the long-term top-track sample is spread across artists.
     * Shannon entropy is normalized to a percentage so the UI can display it easily.
     */
    private WrapResult.Metric diversity(List<SpotifySnapshot.Track> tracks) {
        Map<String, Long> counts = new HashMap<>();

        for (SpotifySnapshot.Track track : tracks) {
            String artistId = null;
            if (track != null && track.artist() != null) {
                artistId = track.artist().id();
            }

            if (artistId != null) {
                if (counts.containsKey(artistId)) {
                    long currentCount = counts.get(artistId);
                    counts.put(artistId, currentCount + 1L);
                } else {
                    counts.put(artistId, 1L);
                }
            }
        }

        if (counts.isEmpty()) {
            return unavailable("percent", "No valid long-term tracks were returned.");
        } else if (counts.size() == 1) {
            return new WrapResult.Metric(0.0, "percent", true, "Shannon entropy within the top-track sample.");
        } else {
            long total = 0L;
            for (long count : counts.values()) {
                total = total + count;
            }

            // Shannon entropy is low when one artist dominates and higher when
            // tracks are distributed more evenly across artists.
            double entropy = 0.0;
            for (long count : counts.values()) {
                double p = count / (double) total;
                entropy = entropy + (-p * Math.log(p));
            }

            double normalizedDiversity = (entropy / Math.log(counts.size())) * 100.0;
            return new WrapResult.Metric(
                    normalizedDiversity,
                    "percent",
                    true,
                    "Diversity within the top 50 track sample, not listening-time distribution."
            );
        }
    }

    /**
     * Compares long-term and short-term track IDs to show taste change and discoveries.
     * The difference percentage is one minus Jaccard similarity of the two sets.
     */
    private WrapResult.TasteChanges tasteChanges(List<SpotifySnapshot.Track> longTracks, List<SpotifySnapshot.Track> shortTracks) {
        Set<String> longIds = ids(longTracks);
        Set<String> shortIds = ids(shortTracks);

        Set<String> union = new HashSet<>();
        for (String trackId : longIds) {
            union.add(trackId);
        }
        for (String trackId : shortIds) {
            union.add(trackId);
        }

        if (union.isEmpty()) {
            WrapResult.Metric emptyShift = unavailable("percent", "Both affinity samples were empty.");
            WrapResult.Metric emptyDiscoveries = unavailable("favorites", "Both affinity samples were empty.");
            return new WrapResult.TasteChanges(emptyShift, emptyDiscoveries);
        } else {
            Set<String> intersection = new HashSet<>();
            for (String trackId : longIds) {
                if (shortIds.contains(trackId)) {
                    intersection.add(trackId);
                }
            }

            Set<String> discoveries = new HashSet<>();
            for (String trackId : shortIds) {
                if (!longIds.contains(trackId)) {
                    discoveries.add(trackId);
                }
            }

            // A larger intersection means the two periods look more alike, so the
            // difference percentage is the complement of their similarity.
            double shiftPercent = (1.0 - (double) intersection.size() / union.size()) * 100.0;
            WrapResult.Metric shiftMetric = new WrapResult.Metric(
                    shiftPercent,
                    "percent",
                    true,
                    "Jaccard comparison of long-term and short-term top-track sets."
            );
            WrapResult.Metric discoveriesMetric = countMetric(
                    discoveries.size(),
                    "favorites",
                    "Recent top tracks that do not appear in your long-term top tracks."
            );

            return new WrapResult.TasteChanges(shiftMetric, discoveriesMetric);
        }
    }

    /** Measures repetition as duplicate track entries in the recent sample. */
    private WrapResult.Metric replay(List<SpotifySnapshot.PlayedTrack> recent) {
        Set<String> ids = new HashSet<>();
        int n = 0;

        for (SpotifySnapshot.PlayedTrack item : recent) {
            String trackId = id(item.track());
            if (trackId != null) {
                ids.add(trackId);
                n = n + 1;
            }
        }

        if (n == 0) {
            return unavailable("percent", "No valid recent listening events were returned.");
        } else {
            // This is repetition inside the returned sample, not Spotify's lifetime
            // play count, which is not included in the API response used here.
            double repeatPercent = (n - ids.size()) * 100.0 / n;
            return new WrapResult.Metric(
                    repeatPercent,
                    "percent",
                    true,
                    "Repeat intensity in the available recent sample, not actual play counts."
            );
        }
    }

    /**
     * Removes duplicate track/timestamp pairs, discards incomplete events, and
     * sorts the remaining events chronologically for interval calculations.
     */
    private List<SpotifySnapshot.PlayedTrack> deduplicateRecent(List<SpotifySnapshot.PlayedTrack> input) {
        List<SpotifySnapshot.PlayedTrack> safeInput = safe(input);
        Map<String, SpotifySnapshot.PlayedTrack> uniqueByKey = new LinkedHashMap<>();

        for (SpotifySnapshot.PlayedTrack item : safeInput) {
            if (item == null) {
                continue;
            }
            if (item.track() == null || item.playedAt() == null) {
                continue;
            }

            // Spotify may return the same event more than once; this key preserves
            // separate plays of the same track when their timestamps differ.
            String key = id(item.track()) + "|" + item.playedAt();
            if (!uniqueByKey.containsKey(key)) {
                uniqueByKey.put(key, item);
            }
        }

        List<SpotifySnapshot.PlayedTrack> result = new ArrayList<>(uniqueByKey.values());
        result.sort(Comparator.comparing(SpotifySnapshot.PlayedTrack::playedAt));
        return result;
    }

    /** Extracts valid track IDs for set-based comparisons. */
    private Set<String> ids(List<SpotifySnapshot.Track> tracks) {
        Set<String> result = new HashSet<>();

        for (SpotifySnapshot.Track track : tracks) {
            String trackId = id(track);
            if (trackId != null) {
                result.add(trackId);
            }
        }

        return result;
    }

    /** Returns a track ID without dereferencing a missing track object. */
    private String id(SpotifySnapshot.Track t) {
        if (t == null) {
            return null;
        } else {
            return t.id();
        }
    }

    /** Represents a metric that could not be calculated from the available sample. */
    private WrapResult.Metric unavailable(String unit, String note) {
        return new WrapResult.Metric(null, unit, false, note);
    }

    /** Converts a nullable Spotify collection into an empty collection when absent. */
    private <T> List<T> safe(List<T> values) {
        if (values == null) {
            return List.of();
        }
        else {
            return values;
        }
    }

    /**
     * Maps Spotify's many specific genre labels into a small set of categories
     * used by the Wrap presentation.
     */
    public static String normalizeGenre(String genre) {
        String value;
        if (genre == null) {
            value = "";
        }
        else {
            value = genre.toLowerCase(Locale.ROOT);
        }

        if (value.contains("rap") || value.contains("hip hop") || value.contains("trap")) {
            return "Hip-Hop";
        }
        else if (value.contains("pop")) {
            return "Pop";
        }
        else if (value.contains("rock")) {
            return "Rock";
        }
        else if (value.contains("electro") || value.contains("dance")) {
            return "Electronic";
        }
        else {
            return "Other";
        }
    }
}
