# 1.0.1

Hotkey and text-input fixes for all five builds (1.21.1 · 1.20.1 · 1.18.2 · 1.16.5 · 1.12.2).

## Fixes
- **AE2 terminal:** after typing a search filter and leaving the search box, the panel hotkey (F9) now opens immediately — no more repeated presses or a short wait. *(1.21.1, 1.20.1, 1.18.2, 1.16.5)*
- **JEI search box:** a letter bound as the hotkey no longer opens the panel or swallows the keystroke. *(1.18.2, 1.16.5)*
- **JEI search box:** focus now also suppresses function-key hotkeys. *(1.16.5)*
- **1.12.2:** letter/symbol hotkeys now work in container screens without a search box (chests, furnaces, …); rebinding keys in Controls no longer opens the panel.

## Notes
- Hotkeys still yield while a text box has focus, so typing is never interrupted.
- 1.12.2: pressing a letter hotkey inside an AE2 terminal still goes to AE's type-to-search.

Replace the old 1.0.0 jar with the 1.0.1 jar matching your Minecraft version — saves, probes and archives are unchanged.
