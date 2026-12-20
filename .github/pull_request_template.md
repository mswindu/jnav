## What and why

<!-- What does this change, and why? Link the issue if there is one. -->

## Checklist

- [ ] `node tools/build.mjs` passes (unit tests included)
- [ ] Checked on the fixture workspace (`tools/mcp-smoke.mjs --strict`) if resolution, answers or the MCP server changed
- [ ] If answers changed: `node tools/regress.mjs` is not worse than the base, and the changed answers it lists are explained above
- [ ] `CHANGELOG.md` updated under *Unreleased* for user-visible changes
- [ ] `docs/` and `docs/ru/` (and the READMEs, if it concerns a newcomer) updated if user-facing behaviour changed
