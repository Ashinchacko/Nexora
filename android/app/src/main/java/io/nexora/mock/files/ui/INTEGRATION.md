# Files workspace

## Paired server

Mount `FilesScreen(client, history, serverName, modifier)` after verified Nexora access and the device unlock prompt. The Files tab and the Home shortcut use the same destination. The data source supplies Root filesystem, the authenticated account's Home and mounted storage through opaque location IDs and relative paths. Catalog refresh runs every ten seconds while the route is visible and started. Cached locations and pages appear immediately. A refresh failure labels them as cached and suspends changes until a new listing succeeds.

The server card opens Root filesystem. Location cards open Home or a mounted volume directly. Breadcrumbs show the absolute server path. Folder views preserve list position across tab changes and keep a bounded set of scroll positions. Files and symbolic links open metadata only. Directory entries show their type, modified date and regular file size. The plus button requires a fresh writable listing. Rename requires a fresh listing and explicit data-source capability. Favorites and recent entries are phone-local to the verified server and Linux account. Browse and metadata operations do not open object contents.

## Offline preview

`FilesScreen(repository, serverName, modifier)` is the native Compose destination. Supply one `FilesRepository` per stable profile ID, not per navigation or render. Use the same route for the dashboard shortcut and Files tab, and wrap it in the profile’s saveable-state scope. `FilesTransferClock(repository)` belongs **once above the navigation host**, outside the Files destination. It advances queued transfers while the activity is started, even on other tabs, pauses when the app backgrounds, and resumes persisted transfers without charging time spent away.

The workspace starts at quick access. “Browse server root” opens `/`; breadcrumb segments jump directly to an ancestor, the up arrow opens the parent, and Back follows visit history. The add button uses the current folder (on the landing page it first opens `/home/alex`, falling back to root). Row menus or a long press enter selection. Copy/cut places virtual paths on a private in-app clipboard; browse to another folder and tap Paste here. “Move to…” has a separate folder picker. The transfer center holds both active and finished operations; enable the optional interruption on a mock upload to try Retry. Editing uses a modal window so leaving via the system Back button or Cancel cannot silently discard a draft.

All icons and image preview illustrations are original vector paths or procedural Compose drawings. No external image assets, content resolver, file picker, OS paths, network, shell commands, or media decoders are used. Archive/media/binary previews are identified as sample metadata, not real extraction or playback.
