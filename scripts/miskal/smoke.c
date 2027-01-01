#include <stdio.h>
#include <stdlib.h>
#include <assert.h>
#include "lct.h"

static float samples[1000000];

int main(int argc, char **argv) {
    const char *options = "{\"threads\":2,\"beam\":1}";
    const char *vocab = "spm-en-1024-v1.model";
    assert(!lct_load_json("missing.fry", vocab, options));
    LctHandle *decoder = lct_load_json("miskal-en.fry", vocab, options);
    assert(decoder && argc > 1);
    for (int i = 1; i < argc; ++i) {
        FILE *file = fopen(argv[i], "rb");
        assert(file);
        size_t count = fread(samples, sizeof(float), 1000000, file);
        assert(count && feof(file));
        fclose(file);
        char *text = lct_transcribe_pcm(decoder, samples, count, 16000);
        assert(text && *text);
        puts(text);
        lct_free_string(text);
    }
    lct_free(decoder);
}
