# Play Store listing

The text and images of the LocaPeer listing on Google Play. Nothing here is part of the app, and nothing is uploaded automatically: after a change, copy it into Play Console.

Each language has a folder named after its Play Console code, such as `en-AU`.

| File | Where it goes in Play Console | Limit |
|---|---|---|
| `title.txt` | App name | 30 characters |
| `short-description.txt` | Short description | 80 characters |
| `full-description.txt` | Full description | 4,000 characters |
| `release-notes/<version>.txt` | Release notes of that version | 500 characters |
| `feature-graphic.png` | Feature graphic | 1024 x 500 px |
| `screenshots/` | Phone screenshots | 2 to 8 images |
| `screenshots-7-inch/` | 7-inch tablet screenshots | 4 to 8 images |
| `screenshots-10-inch/` | 10-inch tablet screenshots | 4 to 8 images |

The release notes of the next version are written in `en-AU` along with the changes they describe: a pull request that users would notice adds its line to that version's file. The release workflow stops if the file is missing or empty, and puts the notes at the top of the GitHub Release. A version without anything to notice still needs a line, such as "Small fixes and improvements".

`PlayStoreTextTest` checks the limits, and that the texts use normal dashes.

`StoreScreenshotsTest` draws the phone screenshots of the chat, message list, contacts and settings. Its comments explain how to run it, and how the map, history and tablet ones are taken.
