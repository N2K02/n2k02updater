## Experimental
- Improved: Updates status and error panels match the app's neutral surfaces, with system-colored actions and status icons.

- Improved: Release metadata and legacy resume checks each use a single bounded managed parser, removing an extra native library.
- Changed: Adopted the verified native NetworkCore successor without enabling cellular downloads or changing install consent.

- Removed: Obsolete Shizuku service and automatic-install compatibility APIs; host apps must use manual installation.
- Fixed: An unsuccessful accelerated Wi-Fi download offers a separate normal download, with confirmation on metered networks.
- Improved: An invalid individual release record no longer hides other independently validated records.

## Stable
- Improved: Verified APK download compatibility and bounded release metadata processing.
- Improved: Clearer neutral update status panels, system-colored actions and concise release notes.
- Changed: Installation is manual only through Android's installer; removed automatic privileged self-installation.
