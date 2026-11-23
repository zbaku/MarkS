// marks-bridge: Zero-dependency native C client for MarkS app-bridge.sock.
// Stage 1 minimal version probe stub; full CLI handlers arrive in Stage 4.
#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif

#include "marks_proto.h"

#include <stdio.h>
#include <string.h>

int main(int argc, char **argv) {
    if (argc >= 2 && (strcmp(argv[1], "--version") == 0 || strcmp(argv[1], "-V") == 0)) {
        printf("marks-bridge proto=%u\n", MARKS_PROTO_VERSION);
        return 0;
    }
    fprintf(stderr, "marks-bridge: Stage 1 stub (full bridge commands land in Stage 4)\n");
    return 2;
}
