# Third-party notices

## Termux terminal libraries

KN-004 uses the published Android library com.termux.termux-app:terminal-view:0.118.0. Its terminal-emulator:0.118.0 dependency is brought in transitively.

The upstream Termux repository is GPLv3-only as a whole. The upstream maintainers explicitly identify terminal-view and terminal-emulator as Apache License 2.0 components based on Android Terminal Emulator. This integration uses only those two libraries; it does not import the Termux application or termux-shared.

Upstream source and licensing:
- https://github.com/termux/termux-app/tree/v0.118.3/terminal-view
- https://github.com/termux/termux-app/tree/v0.118.3/terminal-emulator
- https://github.com/termux/termux-app/blob/v0.118.3/LICENSE.md
- https://github.com/termux/termux-app/wiki/Termux-Libraries

The Apache License 2.0 text is included in docs/licenses/APACHE-2.0.txt.
