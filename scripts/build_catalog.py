#!/usr/bin/env python3
"""Build catalog.json (+ catalog_report.md) for the virtual OTR radio channels.

Everything is derived from the Internet Archive's public endpoints:

  * search    : https://archive.org/advancedsearch.php
  * metadata  : https://archive.org/metadata/{identifier}
  * stream url: https://archive.org/download/{identifier}/{filename}

Nothing is downloaded or re-hosted; the app streams straight from archive.org.

Usage (from the repository root):
    pip install requests
    python3 scripts/build_catalog.py --config channels.json \
        --out-catalog catalog.json --out-report catalog_report.md

Only the standard library plus `requests` is used.
"""

from __future__ import annotations

import argparse
import calendar
import hashlib
import json
import math
import os
import random
import re
import sys
import time
import unicodedata
from collections import OrderedDict
import collections

try:
    import requests
except ImportError:  # pragma: no cover
    sys.stderr.write("The 'requests' package is required: pip install requests\n")
    raise


# --------------------------------------------------------------------------
# Endpoints / politeness
# --------------------------------------------------------------------------
SEARCH_URL = "https://archive.org/advancedsearch.php"
METADATA_URL = "https://archive.org/metadata/{identifier}"
DOWNLOAD_URL = "https://archive.org/download/{identifier}/{filename}"

USER_AGENT = (
    "OldTimeRadioVirtualRadioCatalogBuilder/1.0 "
    "(GitHub Actions build-catalog workflow; app streams directly from archive.org)"
)

REQUEST_TIMEOUT = 60          # seconds
MAX_ATTEMPTS = 5              # retries per request, exponential backoff
SLEEP_BETWEEN_REQUESTS = 1.2  # seconds between distinct Archive URLs
SLEEP_BETWEEN_SERIES = 4.0    # seconds of rest between series
PAGE_ROWS = 200               # search results per page

# Episode length window (spec: roughly 8 to 65 minutes)
MIN_SECONDS = 8 * 60 - 30      # 450
MAX_SECONDS = 65 * 60 + 60     # 4020

# How many items we are willing to inspect per series (newest first).
DEFAULT_MAX_ITEMS_PER_SERIES = 900

# An item whose files look like one-audio-file-per-episode.
LOOSE_MP3_MIN = 4

DEFAULT_SERVERS = ("ia801508.us.archive.org", "ia601508.us.archive.org")

YEAR_RE = re.compile(r"\b(19[2-9][0-9]|20[0-2][0-9])\b")
FULL_DATE_RE = re.compile(r"\b(19[2-9][0-9]|20[0-2][0-9])-(\d{1,2})-(\d{1,2})\b")
MMSS_RE = re.compile(r"^(\d{1,2}):([0-5]\d)(?::([0-5]\d))?$")
HOURS_RE = re.compile(r"^(\d+(?:\.\d+)?)\s*(hrs?|hours?|h)$", re.IGNORECASE)
TRACK_PREFIX_RE = re.compile(
    r"^\s*(?:track|trk|ch|chapter|cd)\s*\.?\s*\d+\s*[._)\-–]?\s*", re.IGNORECASE
)
NO_TITLE_WORDS = {
    "", "unknown", "untitled", "no title", "n a", "na", "none", "test",
    "track", "side a", "side b", "part", "mp3", "audio",
}


# --------------------------------------------------------------------------
# Small helpers
# --------------------------------------------------------------------------
def log(message: str) -> None:
    print(message, flush=True)


def norm_title(text) -> str:
    """Normalised form used for de-duplication (across collections)."""
    if text is None:
        return ""
    value = str(text).lower()
    value = unicodedata.normalize("NFKD", value)
    value = "".join(ch for ch in value if not unicodedata.combining(ch))
    value = re.sub(r"[^a-z0-9]+", " ", value).strip()
    return value


def as_list(value):
    """Archive fields may be a string, a list, or missing."""
    if value is None:
        return []
    if isinstance(value, list):
        return [v for v in value if v is not None]
    return [value]


def parse_length_to_seconds(raw):
    """Parse an Archive ``length`` value. Returns None when unusable.

    Handles plain seconds ("1758.4"), "29:18", "0:29:18" and "0.5 hrs".
    """
    if raw is None or isinstance(raw, bool):
        return None
    if isinstance(raw, (int, float)):
        try:
            value = float(raw)
        except (TypeError, ValueError):
            return None
        if math.isnan(value) or math.isinf(value):
            return None
        return value

    text = str(raw).strip().replace(",", ".")
    if not text:
        return None

    match = MMSS_RE.match(text)
    if match:
        parts = [int(p) for p in match.groups() if p is not None]
        if len(parts) == 3:
            return float(parts[0] * 3600 + parts[1] * 60 + parts[2])
        if len(parts) == 2:
            return float(parts[0] * 60 + parts[1])
        return None

    hours_match = HOURS_RE.match(text)
    if hours_match:
        return float(hours_match.group(1)) * 3600.0

    try:
        value = float(text)
    except ValueError:
        return None
    if math.isnan(value) or math.isinf(value):
        return None
    return value


def clean_title(raw) -> str:
    """Turn an Archive title / filename into something worth showing on screen."""
    text = str(raw or "").strip()
    text = re.sub(r"\.(mp3|m4a|ogg|flac|zip|txt|pdf)$", "", text, flags=re.IGNORECASE)
    text = text.replace("_", " ")
    text = re.sub(r"\s+", " ", text).strip()
    text = TRACK_PREFIX_RE.sub("", text)
    return text.strip(" -_.\t")


def episode_name_from(title, original="") -> str:
    """Best-effort human episode name."""
    candidate = clean_title(title)
    if norm_title(candidate) in NO_TITLE_WORDS or len(candidate) < 3:
        candidate = clean_title(original)
    if norm_title(candidate) in NO_TITLE_WORDS or len(candidate) < 3:
        return ""
    return candidate[:180]


def extract_air_date(item_metadata: dict, title, original) -> str:
    """Return YYYY-MM-DD or YYYY when a broadcast date can be trusted, else ''."""
    md = item_metadata.get("metadata") or {}
    for field in ("date", "broadcast_date", "original_year", "year"):
        for value in as_list(md.get(field)):
            text = str(value).strip()
            full = FULL_DATE_RE.search(text)
            if full:
                year, month, day = int(full.group(1)), int(full.group(2)), int(full.group(3))
                if 1 <= month <= 12 and 1 <= day <= 31:
                    return "%04d-%02d-%02d" % (year, month, day)
            if re.fullmatch(r"(19[2-9][0-9]|20[0-2][0-9])", text):
                return text

    for source in (title, original):
        text = str(source or "")
        full = FULL_DATE_RE.search(text)
        if full:
            year, month, day = int(full.group(1)), int(full.group(2)), int(full.group(3))
            if 1 <= month <= 12 and 1 <= day <= 31:
                return "%04d-%02d-%02d" % (year, month, day)
        years = YEAR_RE.findall(text)
        if years:
            return years[0]
    return ""


def bitrate_of(file_entry: dict) -> int:
    for key in ("bitrate", "bit_rate"):
        raw = file_entry.get(key)
        if raw is None:
            continue
        try:
            value = float(str(raw).strip())
        except (TypeError, ValueError):
            continue
        if value > 0:
            return int(value)
    return 0


def seed_for(*parts) -> int:
    joined = "|".join(str(p) for p in parts)
    return int(hashlib.sha256(joined.encode("utf-8")).hexdigest()[:16], 16)


# --------------------------------------------------------------------------
# HTTP layer (cache + backoff + politeness)
# --------------------------------------------------------------------------
class ArchiveClient:
    def __init__(self, cache_dir=None):
        self.session = requests.Session()
        self.session.headers.update({"User-Agent": USER_AGENT, "Accept": "application/json"})
        self.cache_dir = cache_dir
        self.cache = {}
        self.last_request_at = 0.0
        self.request_count = 0
        if cache_dir:
            os.makedirs(cache_dir, exist_ok=True)

    def _cache_path(self, url: str) -> str:
        key = hashlib.sha256(url.encode("utf-8")).hexdigest()[:32]
        return os.path.join(self.cache_dir, key + ".json")

    def _cached_load(self, url: str):
        if url in self.cache:
            return self.cache[url]
        if self.cache_dir:
            path = self._cache_path(url)
            if os.path.exists(path):
                try:
                    with open(path, "r", encoding="utf-8") as handle:
                        data = json.load(handle)
                    self.cache[url] = data
                    log("    cache hit: %s" % url[:110])
                    return data
                except Exception:
                    pass
        return None

    def _cached_store(self, url: str, data) -> None:
        self.cache[url] = data
        if self.cache_dir:
            try:
                with open(self._cache_path(url), "w", encoding="utf-8") as handle:
                    json.dump(data, handle)
            except Exception as exc:  # pragma: no cover
                log("    warning: could not write cache entry (%s)" % exc)

    def get_json(self, url: str, params=None):
        target = url
        if params:
            from urllib.parse import urlencode
            target = "%s?%s" % (url, urlencode(params, doseq=True))

        cached = self._cached_load(target)
        if cached is not None:
            return cached

        last_error = None
        for attempt in range(1, MAX_ATTEMPTS + 1):
            wait = SLEEP_BETWEEN_REQUESTS - (time.time() - self.last_request_at)
            if wait > 0:
                time.sleep(wait)
            try:
                self.request_count += 1
                response = self.session.get(target, timeout=REQUEST_TIMEOUT)
                self.last_request_at = time.time()
                if response.status_code == 429:
                    delay = min(120.0, 6.0 * (2 ** (attempt - 1)))
                    log("    429 rate limited, sleeping %.0fs (attempt %d/%d)"
                        % (delay, attempt, MAX_ATTEMPTS))
                    time.sleep(delay)
                    continue
                if response.status_code == 404:
                    raise NotFoundError("HTTP 404 for %s" % target[:160])
                if response.status_code != 200:
                    raise RuntimeError("HTTP %d" % response.status_code)
                data = response.json()
                self._cached_store(target, data)
                return data
            except NotFoundError:
                raise
            except Exception as exc:  # network / JSON / 5xx
                last_error = "%s: %s" % (type(exc).__name__, exc)
                delay = min(60.0, 3.0 * (2 ** (attempt - 1)))
                log("    retrying in %.0fs (attempt %d/%d) - %s"
                    % (delay, attempt, MAX_ATTEMPTS, last_error))
                time.sleep(delay)
        raise RuntimeError("request failed for %s (%s)" % (target[:160], last_error))


class NotFoundError(RuntimeError):
    pass


# --------------------------------------------------------------------------
# Archive queries
# --------------------------------------------------------------------------
def search_items(client: ArchiveClient, query: str, fields, rows=PAGE_ROWS,
                 max_rows=2000, sort="created desc"):
    """Page through advancedsearch.php, return the docs list."""
    docs = []
    page = 1
    while len(docs) < max_rows:
        params = OrderedDict()
        params["q"] = query
        params["rows"] = rows
        params["page"] = page
        params["sort[]"] = sort
        params["output"] = "json"
        for field in fields:
            params.setdefault("fl[]", []).append(field)
        payload = client.get_json(SEARCH_URL, params=params)
        response = payload.get("response") or {}
        batch = response.get("docs") or []
        docs.extend(batch)
        num_found = response.get("numFound")
        log("    search matched %s items, page %d returned %d"
            % (num_found, page, len(batch)))
        if len(batch) < rows:
            break
        if num_found is not None and len(docs) >= int(num_found):
            break
        page += 1
    return docs[:max_rows]


def fetch_metadata(client: ArchiveClient, identifier: str) -> dict:
    return client.get_json(METADATA_URL.format(identifier=identifier))


def derive_server_field(metadata: dict) -> str:
    counts = {}
    for entry in metadata.get("files") or []:
        if not isinstance(entry, dict):
            continue
        for key in ("d1", "server", "_server"):
            value = entry.get(key)
            if value:
                value = str(value)
                counts[value] = counts.get(value, 0) + 1
    if counts:
        return sorted(counts.items(), key=lambda kv: (-kv[1], kv[0]))[0][0]
    return DEFAULT_SERVERS[0]


EPISODE_HINT_RE = re.compile(
    r"(?:^|[^a-z])(?:ep|episode|show|no\.?\s*\d|part|\d{1,3}[-_.]\d{1,2}|\d{4}-\d{2}-\d{2})",
    re.IGNORECASE,
)


def looks_like_episode(name: str) -> bool:
    """Reject station jingles / intros on multi-episode uploads.

    A file qualifies when its name carries an episode-ish hint (Ep., number,
    date) - which is the norm for OTRR-style uploads - or when it carries a
    broadcast year, which we can also use as the air date.
    """
    text = str(name or "").replace("_", " ")
    if EPISODE_HINT_RE.search(text):
        return True
    if YEAR_RE.search(text):
        return True
    return False


def pick_mp3_files(files, name_filter=None):
    """Usable MP3 file entries, preferring originals / higher bitrate."""
    candidates = []
    for entry in files:
        if not isinstance(entry, dict):
            continue
        name = entry.get("name")
        if not name:
            continue
        lowered = str(name).lower()
        if lowered.endswith((".m3u", ".m3u8", ".pls")):
            continue
        if not lowered.endswith(".mp3"):
            continue
        if "/" in lowered or "\\" in lowered:
            continue  # nested paths are unreliable for the download URL
        if name_filter and not re.search(name_filter, str(name), re.IGNORECASE):
            continue
        format_name = str(entry.get("format") or "").lower()
        if "derive" in format_name:
            continue  # skip transcoded derivatives, keep originals
        size = entry.get("size")
        try:
            size_value = float(str(size).strip()) if size is not None else None
        except (TypeError, ValueError):
            size_value = None
        if size_value is not None and size_value < 100_000:
            continue  # far too small to be a real episode
        candidates.append(entry)

    def sort_key(entry):
        fmt = str(entry.get("format") or "").lower()
        is_original = 1 if ("original" in fmt or "vbr" in fmt) else 0
        return (-is_original, -bitrate_of(entry), str(entry.get("name")))

    candidates.sort(key=sort_key)
    return candidates


def loose_episode_items(client: ArchiveClient, item_doc: dict, cfg: dict, stats):
    """An item that holds many episodes (one MP3 per episode)."""
    identifier = item_doc.get("identifier")
    metadata = fetch_metadata(client, identifier)
    files = metadata.get("files") or []
    mp3s = [f for f in pick_mp3_files(files, name_filter=cfg.get("file_filter"))
            if looks_like_episode(f.get("name"))]
    if len(mp3s) < LOOSE_MP3_MIN:
        return None

    server = cfg.get("server") or derive_server_field(metadata)
    base = metadata.get("metadata") or {}
    series_default = cfg.get("series_label") or clean_title(base.get("title")) or identifier
    episodes = []
    for entry in mp3s:
        name = str(entry.get("name"))
        duration = parse_length_to_seconds(entry.get("length"))
        if duration is None:
            duration = parse_length_to_seconds(entry.get("playbacktime"))
        title = clean_title(entry.get("title") or name)
        if duration is None or duration <= 0:
            stats.note_unusable_duration()
            stats.skip("no usable duration")
            continue
        if duration < MIN_SECONDS or duration > MAX_SECONDS:
            stats.skip("duration outside 8-65 min")
            continue
        episodes.append({
            "series": series_default,
            "title": episode_name_from(title, name) or series_default,
            "identifier": identifier,
            "filename": name,
            "duration": round(float(duration), 1),
            "air_date": extract_air_date(metadata, title, name),
            "server": str(server),
        })
    if not episodes:
        stats.skip("loose item had no usable MP3s")
        return None
    stats.note_loose_item(identifier, len(episodes))
    return episodes


def single_episode_items(client: ArchiveClient, item_doc: dict, cfg: dict, stats):
    """An item that holds one episode (possibly split over several MP3 parts)."""
    identifier = item_doc.get("identifier")
    metadata = fetch_metadata(client, identifier)
    files = metadata.get("files") or []
    mp3s = pick_mp3_files(files, name_filter=cfg.get("file_filter"))
    if not mp3s:
        stats.skip("no MP3 files in item")
        return []

    base = metadata.get("metadata") or {}
    raw_title = ""
    for value in as_list(base.get("title")) + as_list(item_doc.get("title")):
        text = clean_title(value)
        if norm_title(text) not in NO_TITLE_WORDS:
            raw_title = text
            break
    if not raw_title:
        raw_title = clean_title(identifier)

    series_label = cfg.get("series_label") or ""
    title = raw_title
    if series_label and norm_title(title).startswith(norm_title(series_label)):
        remainder = title[len(series_label):].strip(" -–—:.|/\t")
        title = remainder or title
    display_title = episode_name_from(title, raw_title) or raw_title or identifier

    total = 0.0
    missing = False
    for entry in mp3s:
        duration = parse_length_to_seconds(entry.get("length"))
        if duration is None:
            duration = parse_length_to_seconds(entry.get("playbacktime"))
        if duration is None or duration <= 0:
            missing = True
            stats.note_unusable_duration()
            continue
        total += duration

    if total <= 0:
        stats.skip("no usable duration")
        return []
    if missing and len(mp3s) > 1:
        stats.skip("multi-part item with unknown part length")
        return []
    if total < MIN_SECONDS or total > MAX_SECONDS:
        stats.skip("duration outside 8-65 min")
        return []

    server = cfg.get("server") or derive_server_field(metadata)
    return [{
        "series": series_label or clean_title(identifier),
        "title": display_title[:180],
        "identifier": identifier,
        "filename": str(mp3s[0].get("name")),
        "duration": round(total, 1),
        "air_date": extract_air_date(metadata, raw_title, identifier),
        "server": str(server),
        "parts": len(mp3s),
    }]


def collect_series(client: ArchiveClient, cfg: dict, stats):
    """Search + inspect one curated series, return episode dicts."""
    query = cfg["search_query"]
    max_items = int(cfg.get("max_items") or DEFAULT_MAX_ITEMS_PER_SERIES)
    fields = ["identifier", "title", "mediatype", "created"]

    log("  query: %s" % query)
    docs = search_items(client, query, fields, max_rows=max_items)
    stats.note_matched(len(docs))
    if not docs:
        return []

    # Newest uploads first (they usually carry per-file lengths), audio items
    # ahead of anything else.
    def doc_rank(doc):
        created = str(doc.get("created") or "")
        audio_bonus = 1 if str(doc.get("mediatype") or "") in ("audio", "recordings") else 0
        return (audio_bonus, created)

    docs = sorted(docs, key=doc_rank, reverse=True)

    seen_identifiers = set()
    episodes = []
    inspected = 0
    for doc in docs:
        identifier = doc.get("identifier")
        if not identifier or identifier in seen_identifiers:
            continue
        seen_identifiers.add(identifier)
        if inspected >= max_items:
            break
        inspected += 1
        try:
            loose = loose_episode_items(client, doc, cfg, stats)
        except NotFoundError:
            stats.skip("item gone (404)")
            continue
        except Exception as exc:
            stats.note_error("%s: %s" % (identifier, exc))
            log("    ! could not read %s (%s)" % (identifier, exc))
            continue
        if loose:
            episodes.extend(loose)
            continue
        try:
            singles = single_episode_items(client, doc, cfg, stats)
        except NotFoundError:
            stats.skip("item gone (404)")
            continue
        except Exception as exc:
            stats.note_error("%s: %s" % (identifier, exc))
            log("    ! could not read %s (%s)" % (identifier, exc))
            continue
        episodes.extend(singles)

    log("  kept %d episodes from %d items inspected" % (len(episodes), inspected))
    label = cfg.get("series_label") or cfg["series"]
    for episode in episodes:
        episode["series"] = label
    return episodes


# --------------------------------------------------------------------------
# Stats / reporting
# --------------------------------------------------------------------------
class SeriesStats:
    def __init__(self, channel_id: str, cfg: dict):
        self.channel_id = channel_id
        self.series = cfg["series"]
        self.query = cfg.get("search_query") or ("identifiers override (%d)"
                                                 % len(cfg.get("identifiers") or []))
        self.overridden = bool(cfg.get("identifiers"))
        self.matched = 0
        self.kept = 0
        self.exclusions = {}
        self.errors = []
        self.loose_items = []
        self.unusable_duration = 0

    def note_matched(self, count: int) -> None:
        self.matched += int(count)

    def skip(self, reason: str) -> None:
        self.exclusions[reason] = self.exclusions.get(reason, 0) + 1

    def note_error(self, message: str) -> None:
        self.errors.append(message)

    def note_unusable_duration(self) -> None:
        self.unusable_duration += 1

    def note_loose_item(self, identifier: str, count: int) -> None:
        self.loose_items.append((identifier, count))

    @property
    def flags(self):
        flags = []
        if self.kept == 0:
            flags.append("**ZERO EPISODES** - this series contributes nothing")
        elif self.kept < 10:
            flags.append("**VERY FEW EPISODES (%d)** - channel will repeat often" % self.kept)
        if self.matched == 0 and not self.overridden:
            flags.append("**SEARCH MATCHED NOTHING** - check the query / identifiers")
        if self.matched and not self.kept:
            flags.append("**MATCHES FOUND BUT ALL FILTERED OUT** - durations likely missing")
        if self.unusable_duration and self.kept == 0:
            flags.append("**NO USABLE DURATIONS PARSED**")
        if len(self.errors) > 3:
            flags.append("**%d REQUEST/METADATA ERRORS**" % len(self.errors))
        return flags


def utc_to_ms(text) -> int:
    """Parse a 'YYYY-MM-DDTHH:MM:SSZ' UTC timestamp to epoch milliseconds.

    Uses calendar.timegm, NOT time.mktime: mktime interprets the struct as
    *local* time, which would shift the playhead by the build machine's UTC
    offset (up to 14 hours of drift in the schedule).
    """
    try:
        return calendar.timegm(time.strptime(str(text).strip(), "%Y-%m-%dT%H:%M:%SZ")) * 1000
    except (ValueError, TypeError, OverflowError):
        raise SystemExit("epoch_utc must look like 2026-01-01T00:00:00Z (got %r)" % (text,))


def build_playlist(series_buckets, seed: int):
    """Master playlist for one channel.

    * The series is picked first, then the episode inside it (a seeded shuffle
      per series), never the other way round.
    * Fairness: at every slot the series with the most episodes still in reserve
      plays (ties broken by a seeded rotation offset). A 900-episode series and
      a 40-episode one alternate while both have stock, so the big one never
      swamps the small one; once the small ones run dry its surplus is spread
      through the tail instead of clumping at one end.
    * No series twice in a row whenever any other series still has episodes
      (asserted below; a violation means the algorithm regressed).
    * Deterministic: same seed -> identical order on every device and run.
    """
    pools = []
    for index, bucket in enumerate(series_buckets):
        episodes = list(bucket["episodes"])
        if not episodes:
            continue
        rng = random.Random(seed_for("shuffle", seed, bucket["series"], index,
                                     len(episodes)))
        rng.shuffle(episodes)
        pools.append({
            "series": bucket["series"],
            "queue": collections.deque(episodes),
            # seeded rotation offset so ties do not always break the same way
            "tie": rng.random(),
        })
    if not pools:
        return []

    total = sum(len(pool["queue"]) for pool in pools)
    previous = None
    playlist = []
    for _ in range(total):
        candidates = [p for p in pools if p["queue"]]
        eligible = [p for p in candidates if p["series"] != previous] or candidates
        chosen = max(eligible, key=lambda p: (len(p["queue"]), -p["tie"]))
        assert chosen["series"] != previous or len(candidates) == 1, \
            "adjacent repeat of series %s" % chosen["series"]
        playlist.append(dict(chosen["queue"].popleft()))
        previous = chosen["series"]
    return playlist


def deduplicate(channels_out):
    """Drop repeats of the same series+title inside one channel, and report
    cross-channel reuse (allowed, but worth knowing about)."""
    notes = []
    for channel in channels_out:
        seen = set()
        kept = []
        dropped = 0
        for episode in channel["episodes"]:
            key = (norm_title(episode["series"]), norm_title(episode["title"]))
            if key in seen:
                dropped += 1
                continue
            seen.add(key)
            kept.append(episode)
        if dropped:
            notes.append("channel %s: removed %d duplicate series+title episodes"
                         % (channel["id"], dropped))
        channel["episodes"] = kept
        channel["episode_count"] = len(kept)
        channel["total_duration_seconds"] = round(sum(e["duration"] for e in kept), 1)
    return notes


# --------------------------------------------------------------------------
# Main
# --------------------------------------------------------------------------
def load_config(path: str) -> dict:
    with open(path, "r", encoding="utf-8") as handle:
        config = json.load(handle)
    if not isinstance(config, dict) or not config.get("channels"):
        raise SystemExit("channels.json must be an object with a 'channels' array")
    return config


def build(config: dict, client: ArchiveClient, now: str):
    epoch_utc = config.get("epoch_utc", "2026-01-01T00:00:00Z")
    epoch_ms = utc_to_ms(epoch_utc)
    channels_out = []
    all_stats = []

    for channel in config["channels"]:
        channel_id = channel["id"]
        log("=" * 72)
        log("Channel %s (%s)" % (channel_id, channel.get("name", "")))
        buckets = []
        for cfg in channel.get("series", []):
            stats = SeriesStats(channel_id, cfg)
            all_stats.append(stats)
            log("-" * 60)
            log("Series: %s" % cfg["series"])
            if cfg.get("identifiers"):
                episodes = []
                stats.note_matched(len(cfg["identifiers"]))
                for identifier in cfg["identifiers"]:
                    doc = {"identifier": identifier, "title": identifier}
                    try:
                        loose = loose_episode_items(client, doc, cfg, stats)
                    except Exception as exc:
                        stats.note_error("%s: %s" % (identifier, exc))
                        log("    ! could not read %s (%s)" % (identifier, exc))
                        loose = None
                    if loose:
                        episodes.extend(loose)
                        continue
                    try:
                        episodes.extend(single_episode_items(client, doc, cfg, stats))
                    except Exception as exc:
                        stats.note_error("%s: %s" % (identifier, exc))
                        log("    ! could not read %s (%s)" % (identifier, exc))
                label = cfg.get("series_label") or cfg["series"]
                for episode in episodes:
                    episode["series"] = label
            else:
                episodes = collect_series(client, cfg, stats)
            stats.kept = len(episodes)
            buckets.append({"series": cfg.get("series_label") or cfg["series"],
                            "episodes": episodes})
            time.sleep(SLEEP_BETWEEN_SERIES)

        seed = seed_for("channel", channel_id)
        playlist = build_playlist(buckets, seed)
        channels_out.append({
            "id": channel_id,
            "name": channel.get("name", channel_id.title()),
            "tagline": channel.get("tagline", ""),
            "accent": channel.get("accent", "#FFB300"),
            "seed": seed,
            "episode_count": len(playlist),
            "total_duration_seconds": round(sum(e["duration"] for e in playlist), 1),
            "episodes": playlist,
        })
        log("=> %d episodes, %.1f hours total"
            % (len(playlist), sum(e["duration"] for e in playlist) / 3600.0))

    dedupe_notes = deduplicate(channels_out)

    catalog = {
        "schema_version": 1,
        "generated_at_utc": now,
        "epoch_utc": epoch_utc,
        "epoch_utc_ms": epoch_ms,
        "source": "Internet Archive (archive.org), streamed directly",
        "stream_url_pattern": DOWNLOAD_URL,
        "channels": channels_out,
    }
    return catalog, all_stats, dedupe_notes


def render_report(catalog: dict, stats_list, dedupe_notes) -> str:
    lines = []
    lines.append("# Catalog report")
    lines.append("")
    lines.append("Generated `%s` by `scripts/build_catalog.py`. Every number below comes from "
                 "live archive.org responses - nothing was invented or filled in silently."
                 % catalog["generated_at_utc"])
    lines.append("")

    flagged = [s for s in stats_list if s.flags]
    lines.append("## Needs attention")
    lines.append("")
    if not flagged:
        lines.append("No series flagged. A manual skim is still recommended.")
        lines.append("")
        lines.append("<details><summary>Series with warnings</summary>")
        lines.append("")
        lines.append("None.")
        lines.append("")
        lines.append("</details>")
    else:
        lines.append("| Channel | Series | Problem |")
        lines.append("| --- | --- | --- |")
        for stats in flagged:
            lines.append("| `%s` | %s | %s |"
                         % (stats.channel_id, stats.series, "; ".join(stats.flags)))
    lines.append("")

    by_channel = {}
    for stats in stats_list:
        by_channel.setdefault(stats.channel_id, []).append(stats)

    lines.append("## Channels")
    for channel in catalog["channels"]:
        lines.append("")
        lines.append("### %s (`%s`)" % (channel["name"], channel["id"]))
        lines.append("")
        lines.append("- Playlist: **%d episodes**, **%.1f hours** before it repeats"
                     % (channel["episode_count"], channel["total_duration_seconds"] / 3600.0))
        counts = {}
        for episode in channel["episodes"]:
            counts[episode["series"]] = counts.get(episode["series"], 0) + 1
        lines.append("- Series share of the playlist: %s"
                     % (", ".join("%s **%d**" % (k, v) for k, v in
                                  sorted(counts.items(), key=lambda kv: -kv[1])) or "*none*"))
        lines.append("")
        lines.append("| Series | Query | Items matched | Episodes kept | Excluded (by reason) | Status |")
        lines.append("| --- | --- | --- | --- | --- | --- |")
        for stats in by_channel.get(channel["id"], []):
            exclusions = ", ".join("%s: %d" % (k, v)
                                   for k, v in sorted(stats.exclusions.items(),
                                                      key=lambda kv: -kv[1])) or "-"
            status = "; ".join(stats.flags) if stats.flags else "ok"
            query = str(stats.query).replace("|", "\\|")
            lines.append("| %s | `%s` | %d | %d | %s | %s |"
                         % (stats.series, query, stats.matched, stats.kept, exclusions, status))
        errored = [s for s in by_channel.get(channel["id"], []) if s.errors]
        if errored:
            lines.append("")
            lines.append("<details><summary>Request errors (%d)</summary>"
                         % sum(len(s.errors) for s in errored))
            lines.append("")
            for stats in errored:
                for error in stats.errors[:25]:
                    lines.append("- %s: %s" % (stats.series, error))
            lines.append("")
            lines.append("</details>")
    lines.append("")

    if dedupe_notes:
        lines.append("## De-duplication")
        lines.append("")
        for note in dedupe_notes:
            lines.append("- %s" % note)
        lines.append("")

    lines.append("## Notes / known limits")
    lines.append("")
    lines.append("- Durations come from the Archive per-file `length` field, parsed both as plain "
                 "seconds and as mm:ss. Files where no duration can be parsed are excluded and counted above.")
    lines.append("- Only MP3 files are used. Zips, m3u/pls playlists, torrent/log files and "
                 "subdirectory paths are skipped; transcoded derivatives are skipped in favour of originals.")
    lines.append("- Multi-part episodes survive only when every part reports a length; the stored "
                 "duration is the sum and playback starts at part 1 (the player then decides what happened).")
    lines.append("- Membership is curated by series here, never by archive.org genre tags.")
    lines.append("- The app trusts the player's measured duration when it disagrees with the catalog.")
    lines.append("")
    return "\n".join(lines)


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description="Build the OTR channel catalog.")
    parser.add_argument("--config", default="channels.json")
    parser.add_argument("--out-catalog", default="catalog.json")
    parser.add_argument("--out-report", default="catalog_report.md")
    parser.add_argument("--cache-dir", default=os.environ.get("CATALOG_CACHE", ""))
    args = parser.parse_args(argv)

    root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))

    def resolve(path: str) -> str:
        return path if os.path.isabs(path) else os.path.join(root, path)

    config = load_config(resolve(args.config))
    client = ArchiveClient(cache_dir=args.cache_dir or None)
    now = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())

    catalog, stats_list, dedupe_notes = build(config, client, now)

    out_catalog = resolve(args.out_catalog)
    out_report = resolve(args.out_report)
    with open(out_catalog, "w", encoding="utf-8") as handle:
        json.dump(catalog, handle, ensure_ascii=False, separators=(",", ":"))
        handle.write("\n")
    with open(out_report, "w", encoding="utf-8") as handle:
        handle.write(render_report(catalog, stats_list, dedupe_notes))

    log("=" * 72)
    log("catalog.json written: %d channels, %d episodes total"
        % (len(catalog["channels"]), sum(c["episode_count"] for c in catalog["channels"])))
    log("archive.org requests made: %d" % client.request_count)
    empty = [c["id"] for c in catalog["channels"] if c["episode_count"] == 0]
    if empty:
        log("ERROR: channels with zero episodes: %s" % ", ".join(empty))
        return 1
    weak = [s for s in stats_list if s.flags]
    if weak:
        log("WARNING: %d series flagged, see catalog_report.md" % len(weak))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
