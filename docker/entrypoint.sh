#!/bin/sh
# Entrypoint for the signal-cli drop-in image.
#
#   docker run ... IMAGE                 -> daemon (HTTP JSON-RPC + SSE on 0.0.0.0:8080), Hermes Agent compatible
#   docker run ... IMAGE daemon ...      -> daemon with custom arguments
#   docker run ... IMAGE link -n NAME    -> link as a secondary device (QR / sgnl:// URI)
#   docker run ... IMAGE send ...        -> any other signal-cli subcommand
#   docker run ... IMAGE --version       -> signal-cli version / --help
#
# Environment:
#   SIGNAL_ACCOUNT          E.164 phone number (or ACI) used with -a; optional when only one account is stored
#   SIGNAL_DATA_DIR         data directory inside the container (default /data, mount a volume here)
#   CENSORSHIP_CIRCUMVENTION  1 (default) enables domain fronting; 0/false/no/off disables it
#   TLS_PROXY               optional Signal TLS proxy (host[:port] or https://signal.tube/#host); takes priority
#   SIGNAL_DAEMON_ARGS      override the default daemon args (default: --http=0.0.0.0:8080 --no-receive-stdout)
set -eu

BIN="${SIGNAL_CLI_BIN:-/opt/signal-cli/bin/signal-cli}"
DATA_DIR="${SIGNAL_DATA_DIR:-/data}"

# Prints the global flags (before the subcommand). $1: "with-account" or "no-account".
build_flags() {
    flags="--data-dir ${DATA_DIR}"
    if [ "$1" = "with-account" ] && [ -n "${SIGNAL_ACCOUNT:-}" ]; then
        flags="${flags} -a ${SIGNAL_ACCOUNT}"
    fi
    case "${CENSORSHIP_CIRCUMVENTION:-1}" in
        0|false|no|off) ;;
        *) flags="${flags} --censorship-circumvention" ;;
    esac
    if [ -n "${TLS_PROXY:-}" ]; then
        flags="${flags} --tls-proxy ${TLS_PROXY}"
    fi
    printf '%s' "${flags}"
}

case "${1:-}" in
    --version|-V|-h|--help)
        exec "${BIN}" "$@"
        ;;
    link)
        # `link` must not be given -a.
        FLAGS="$(build_flags no-account)"
        # shellcheck disable=SC2086
        exec "${BIN}" ${FLAGS} "$@"
        ;;
    "")
        if [ -z "${SIGNAL_DAEMON_ARGS:-}" ]; then
            DAEMON_ARGS="--http=0.0.0.0:8080 --no-receive-stdout"
        else
            DAEMON_ARGS="${SIGNAL_DAEMON_ARGS}"
        fi
        FLAGS="$(build_flags with-account)"
        # shellcheck disable=SC2086
        exec "${BIN}" ${FLAGS} daemon ${DAEMON_ARGS}
        ;;
    *)
        FLAGS="$(build_flags with-account)"
        # shellcheck disable=SC2086
        exec "${BIN}" ${FLAGS} "$@"
        ;;
esac
