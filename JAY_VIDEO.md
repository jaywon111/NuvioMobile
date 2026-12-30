# Jay Video

Fork of [NuvioMobile](https://github.com/NuvioMedia/NuvioMobile), GPL-3.0 (see LICENSE).
Renamed Jay Video, package `com.jaywon111.jayvideo`. Built as the **full** flavor so
plugins/addons stay enabled exactly as upstream.

Downloads: upstream already downloads direct files and torrents. This fork also
accepts HLS (`.m3u8`) streams from addons: it picks the highest-bandwidth variant,
downloads the init segment + media segments (AES-128 decryption supported) and
merges them into one playable `.ts` file for offline watching. DASH (`.mpd`) and
ClearKey streams remain unsupported, same as upstream.
