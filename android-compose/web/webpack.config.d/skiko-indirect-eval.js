// Skiko 0.156 (the Skia runtime Compose Multiplatform 1.13 serves the browser) ships an Emscripten
// loader with dynamic-linking support, which installs the EM_ASM/EM_JS snippets of side modules it
// loads with a direct eval(). A direct eval stops Terser from mangling or dropping anything in
// every scope around it, and in letta-web.js that left Skiko's loader, @js-joda/core and the
// Kotlin glue unminified: about 26 KB gzip of the bundle. That eval never runs here: skiko.wasm
// carries no EM_ASM/EM_JS, and the page loads no side modules (Skiko leaves
// Module.dynamicLibraries empty). The loader in web/webpack/ rewrites the two calls to the
// indirect (0, eval)(...) form, which Terser can minify around, and fails the build if a Skiko
// update changes them.
;(function (config) {
    const path = require("path");
    config.module.rules.push({
        test: /[\\/]skiko\.mjs$/,
        use: [path.resolve(__dirname, "../../../../web/webpack/skiko-indirect-eval-loader.js")],
    });
})(config);
