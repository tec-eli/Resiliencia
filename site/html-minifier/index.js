// Docusaurus and html-webpack-plugin load html-minifier-terser with require(). That package is no longer
// maintained and has known vulnerabilities, so package.json replaces it with this one.
exports.minify = async (html, options) => (await import('html-minifier')).minify(html, options);
