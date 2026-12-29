"""Match parsed recorder host names without doing a DNS lookup."""

import ipaddress


def is_loopback_host(host, *, numeric_only=False):
    if not host:
        return False
    if host.lower() == "localhost":
        return not numeric_only
    # Reject scopes and embedded IPv4. Require an unambiguous dotted decimal spelling
    # even on Python versions that accept leading zeroes.
    if "%" in host or (":" in host and "." in host):
        return False
    try:
        address = ipaddress.ip_address(host)
    except ValueError:
        return False
    return address.is_loopback and (address.version == 6 or str(address) == host)
