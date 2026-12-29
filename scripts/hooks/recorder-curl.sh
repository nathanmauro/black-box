# Sourced by the two hooks and the CLI. The decision applies to just this request.
blackbox_loopback_url() {
    local LC_ALL=C authority host address
    local octet='(0|[1-9][0-9]?|1[0-9]{2}|2[0-4][0-9]|25[0-5])'
    [[ "$1" =~ ^[Hh][Tt][Tt][Pp][Ss]?://([^/?#]+) ]] || return 1
    authority="${BASH_REMATCH[1]##*@}"
    [[ "$authority" =~ ^([^:]+|\[[0-9:]+\])(:[0-9]+)?$ ]] || return 1
    host="${BASH_REMATCH[1]}"
    if [[ "$host" =~ ^[Ll][Oo][Cc][Aa][Ll][Hh][Oo][Ss][Tt]$ || "$host" =~ ^127(\.$octet){3}$ ]]; then
        return 0
    fi

    # :: must stand for at least one zero group. Omit it and count the written groups.
    [[ "$host" == \[*\] ]] || return 1
    address="${host:1:${#host}-2}"
    case "$address" in
        ::*) address="${address#::}" ;;
        *::*) address="${address/::/:}" ;;
        *) [[ "$address" =~ ^(0{1,4}:){7}0{0,3}1$ ]]; return ;;
    esac
    [[ "$address" =~ ^(0{1,4}:){0,6}0{0,3}1$ ]]
}

blackbox_curl() {
    local url="$1" direct="${no_proxy:-${NO_PROXY:-}}"
    shift
    # A list entry like localhost also matches subdomains. Only a complete star disables
    # every proxy, so leave the user's value intact unless the actual target is local.
    if blackbox_loopback_url "$url"; then
        direct='*'
    fi
    command curl -q --noproxy "$direct" "$@" -- "$url"
}
