# site/_legacy — the previous GitHub Pages site

The site built before the move to Docusaurus. Only one file is still in use:

- `resiliencia-javadoc.css` — the `stylesheetfile` that restyles the aggregated Javadoc to match the site.
  `.github/workflows/pages.yml` uses it on every deploy.

The rest (`index.html`, `patterns/` and `assets/`) is kept for reference and is not deployed.

## Generating the aggregated Javadoc locally

The Javadoc is not committed. Every deploy generates it from the source. `resiliencia-stress` and `resiliencia-examples`
are excluded: both fail `javadoc:aggregate` on a JPMS module-path conflict, and neither is part of the public API.
`resiliencia-spring` is excluded too, because it is not published yet.

```bash
# from the repository root
mvn -pl '!resiliencia-stress,!resiliencia-examples,!resiliencia-spring' javadoc:aggregate -Dstylesheetfile="$(pwd)/site/_legacy/resiliencia-javadoc.css"
```

```powershell
# from the repository root (PowerShell)
mvn -pl '!resiliencia-stress,!resiliencia-examples,!resiliencia-spring' javadoc:aggregate "-Dstylesheetfile=$PWD\site\_legacy\resiliencia-javadoc.css"
```

The output is in `target/reports/apidocs/`. Maven does not notice a change in the stylesheet alone, so delete that folder
first to rebuild it. To see it in the local site, copy it to `site/static/apidocs/`, which git ignores.
