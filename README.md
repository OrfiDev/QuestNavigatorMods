# QuestNavigatorMods

Made with GPT 5.6 Sol, 6 Astra, Claude Opus 5, Fable 5.1. There's a bunch of slop but I did do a few refactoring passes to reduce it but eh whatever the code is good enough now imo. The rest of the readme except the credits is AI-generated which I couldn't be bothered to edit manually but it isn't broadly incorrect so whatever.

Libxposed API 102 module for the Quest Library panel, with a small Material 3 Expressive settings app.

Settings control grid density and alignment, thumbstick page speed, the expanded labelled sidebar, what is shown and hidden, sideloaded-app promotion, high-resolution icons and store names/artwork. **Show and hide** holds a submenu for the sidebar tabs and one for the bottom-bar buttons; **Hide apps** lists everything the library can show, system apps included, so Store, Chats and the rest that the library will not otherwise let go of can be switched off like anything else. Defaults: aligned 6 × 4 grid, 2× page speed, expanded tabs pinned to the top, Store/Horizon+/Worlds and User/People hidden. A tile is sized from the grid's reference width alone, so the reference grows with the row count and the tiles shrink to fit; more rows than the columns account for leaves the grid centred with side margins. Search and Sort are retained; Sort stays last and opens above its button.

Use **Kill launcher** after changing settings, then reopen Library. Settings travel through Xposed's remote preferences; the settings app needs no root.

## Source layout

| File | Does |
|---|---|
| `QuestNavigatorMods` | Entry point. Installs the Library hooks, the app-manager token provider and the "Restore App" suppressor. |
| `NavigatorLayout` | Grid, page speed, tabs, sidebar and bottom bar. Every hook is located by a retained source marker via DexKit and validated by shape. |
| `Sideloaded` | Promotes launcher apps out of Unknown Sources, renders 512 px icons, merges store artwork, batches redraws. |
| `MetaStore` | Store names and artwork from Meta, with the community catalogue as fallback. |
| `Worker` | Daemon executors, network check, atomic file write, HTTP. |
| `SettingsActivity` | The settings screen. |

## Sideloaded apps

An app with an enabled, exported MAIN activity in INFO, LAUNCHER or LEANBACK_LAUNCHER appears in the normal library under its launcher label, matching VR Shell's launch order. Others stay in Unknown Sources.

Asking the app manager for unknown sources makes it scan for them, and after a boot Library's own apps arrive behind that scan. The query is only widened while some installed launcher app has not been seen yet; once every one is remembered, Library's plain query is left alone and the remembered records top up its last page.

Promotion runs on the thread Library decodes its whole app list on, its own apps included, so it only reads what is already in memory. A package seen for the first time goes on screen at once and is prepared on a worker: its label is read and remembered, its icon is rendered to a PNG beside Library's own files and passed on as a `file:` URI, and its store name and artwork are fetched. Every late arrival is pushed through the app manager's own package-changed callback, batched on its own thread so a boot with many apps causes a few redraws rather than one per icon, or one at the end.

Existing square artwork is preserved. A raster icon is reloaded at the highest density; an adaptive icon is composited from its own layers, because drawing one onto a software bitmap drops the foreground. Quest supplies the adaptive-icon shape; no mask or background is added. An app with no icon keeps Library's placeholder.

**Store names and artwork** asks Meta first, with the same persisted queries the app manager uses (`AppsForPackageNames`, then the store record for the name and the listing's icon, cover and icon layers). Both need the signed-in account token, which only the app manager holds, so the module also runs there and hands the token to Library through permission-guarded, package-targeted broadcasts. Library asks on start, the app manager offers on its start and on rotation, and Library keeps the last token so a restart works without the app manager. When Meta does not know a package, or there is no token, the community catalogue Lightning Launcher uses (threethan/MetaMetadata, keyed by package name) supplies the name, icon and square art.

Answers are saved beside the rendered icons and refreshed weekly. An answer the community catalogue gave only because Meta could not be asked — paused by a rate limit, failing, or no token yet — is kept and shown like any other, but is marked provisional and asked about again as soon as Meta is reachable rather than held for the week. An answer Meta gave, or that the community gave for a package Meta says it does not know, is settled and keeps the full week. A package neither source knows is a permanent miss until **Clear saved artwork**. A failed or refused query caches nothing and rests that package for ten minutes; a rate limit pauses all lookups for ten minutes; no network means no attempt, and the apps on screen are asked for as soon as the headset connects. Everything saved for a package is discarded when it is installed, updated or removed. None of it expires on its own, so a start also drops what belongs to a package that is no longer a launcher app, and every rendered icon whose version is no longer the installed one — an app removed or updated while Library was not running is never announced to it.

## Hiding apps

Library already hides apps; it just refuses to offer it for `com.oculus.store` and for tiles that are
not ordinary packages, which is why Store, Chats and the other system apps have no **Hide** in their
menu. The blocklist is emptied, and a tile whose type is an app all the same is presented as an ordinary
package for as long as Library is asking about it — which has to include the label and icon lookups,
not only the one that decides the actions, because each switches on the tile's own type and the
branch a system app lands in has no answer for Hide. Every decision stays Library's own; nothing
about which apps are hidden is kept here.

| Sidebar tabs | Bottom bar |
|---|---|
| All, Apps, Store, Horizon+, Worlds, Downloads, Hidden, Unknown sources, PC VR, Prototypes, For work, For school, Employee only | User, People, Loft, Library, Store, Browser, Search, Quick controls, Notifications, Personal display |

Library shows whichever of these its own build defines; a name it does not have is a switch that
never applies. Store, Horizon+ and Worlds start hidden, as do the User and People buttons.

## Restore App warning

The app manager warns on every launch of a store app whose installed binary is not the store-signed one. The receiver that makes that decision is skipped while the setting is on; the launch itself is untouched. The module logs `Skipped Restore App warning` each time.

## Building

Android SDK 37 and JDK 17 or newer:

```
./gradlew :app:assembleDebug
```

Install `build/app/outputs/apk/debug/app-debug.apk`, enable the module for `com.oculus.panelapp.library` and `com.oculus.ocms`, and reboot for first-time activation. The app manager scope only provides the token and the warning suppressor. Adding a scope on an update needs the same reboot.

`./build.ps1` increments the version, builds, verifies debug signing and tries `adb install -r`; `-RestartLauncher` force-stops Library afterwards. Versioned APKs land in `builds/`. It uses `JAVA_HOME` and `ANDROID_HOME`, or the standard Windows SDK path:

```powershell
.\build.ps1 -JavaHome 'C:\Program Files\OpenJDK\jdk-22.0.2'
```

The Parcelable hooks cover app-manager queries and live package updates without repository dependencies or obfuscated names; versions 1042 and 1046 share the contract. Layout hooks read the dex Library already has mapped. Each is found by a source marker and then checked against the shape it expects, which is the latest firmware's: the grid, page speed and menu placement also match the older PTC build, the sidebar and bottom bar do not and log as unsupported there. Future Meta changes cannot be guaranteed; an unsupported feature logs an error and keeps the original behaviour. See TASKS.md for what still needs headset verification.

## Credits

- [**threethan**](https://github.com/threethan): MetaMetadata and Lightning Launcher which I used as reference for some parts.
- [**ellie**](https://github.com/ptrpaws): Original script to get images, though I do use a different GraphQL query to get the real Navigator icons and names.