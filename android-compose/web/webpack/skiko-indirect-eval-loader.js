// Rewrites the two direct eval() calls in Skiko's Emscripten loader (skiko.mjs) to indirect
// (0, eval)(...) calls. See webpack.config.d/skiko-indirect-eval.js for why.
"use strict";

const DIRECT_EVAL = /=eval\(func\)/g;
const EXPECTED = 2;

module.exports = function skikoIndirectEval(source) {
    const found = (source.match(DIRECT_EVAL) || []).length;
    if (found !== EXPECTED) {
        // A Skiko update changed its loader: fail rather than ship it unmangled or half-patched.
        throw new Error(
            `skiko.mjs: expected ${EXPECTED} direct eval(func) calls, found ${found}; ` +
                "re-check web/webpack.config.d/skiko-indirect-eval.js against this Skiko version",
        );
    }
    return source.replace(DIRECT_EVAL, "=(0,eval)(func)");
};
