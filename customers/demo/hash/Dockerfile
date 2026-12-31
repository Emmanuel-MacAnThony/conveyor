# The demo customer's image. Build from customers/demo:
#   docker build -f customers/demo/hash/Dockerfile -t demo/hash:dev customers/demo
# Named demo/..., not conveyor/...: it's the customer's image, not ours.

# ---------- Stage 1: build (thrown away) ----------
FROM golang:1.26 AS build
WORKDIR /src
COPY go.mod ./
COPY hash ./hash
# CGO_ENABLED=0: a fully static binary, so it runs on an empty base with no C library.
# -trimpath -s -w: no local paths or debug symbols in the binary; smaller, nothing to leak.
RUN CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o /out/hash ./hash

# ---------- Stage 2: run ----------
# scratch is completely empty: no OS, no shell, no package manager. The binary is the
# whole image, so there's nothing else in it to break or misuse.
FROM scratch
COPY --from=build /out/hash /hash
# Numeric, because scratch has no /etc/passwd to look a name up in.
USER 10001
EXPOSE 8080
ENTRYPOINT ["/hash"]
