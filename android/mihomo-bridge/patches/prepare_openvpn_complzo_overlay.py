#!/usr/bin/env python3
"""
Patches a temporary copy of mihomo's `transport/openvpn` package to auto-adapt
`comp-lzo` / `compress` framing from server `PUSH_REPLY`, matching official
OpenVPN client behavior.

Auto-disables itself as soon as upstream mihomo adds native support for pushed
`comp-lzo` / `compress` directives in `transport/openvpn/push.go`.

Usage:
    prepare_openvpn_complzo_overlay.py <mihomo_mod_dir> <tmp_dir>

Outputs `<tmp_dir>/mihomo` to stdout when a patched module copy is created
(for use via `GOWORK`), or outputs nothing when skipped (upstream already fixed).
"""

import os
import shutil
import stat
import sys


def log(msg: str) -> None:
    print(f"[mihomo-patch] {msg}", file=sys.stderr)


def patch_once(content: str, target: str, replacement: str, label: str) -> str:
    if target not in content:
        raise ValueError(f"anchor not found: {label}")
    if content.count(target) != 1:
        raise ValueError(f"anchor not unique ({content.count(target)}): {label}")
    return content.replace(target, replacement, 1)


def make_writable(path: str) -> None:
    for root, dirs, files in os.walk(path):
        os.chmod(root, os.stat(root).st_mode | stat.S_IWUSR)
        for name in files:
            fp = os.path.join(root, name)
            if not os.path.islink(fp):
                os.chmod(fp, os.stat(fp).st_mode | stat.S_IWUSR)


def main() -> int:
    if len(sys.argv) != 3:
        log("usage: prepare_openvpn_complzo_overlay.py <mihomo_mod_dir> <tmp_dir>")
        return 1

    mihomo_dir = os.path.abspath(sys.argv[1])
    tmp_dir = os.path.abspath(sys.argv[2])

    push_src_path = os.path.join(mihomo_dir, "transport", "openvpn", "push.go")
    client_src_path = os.path.join(mihomo_dir, "transport", "openvpn", "client.go")

    if not os.path.isfile(push_src_path) or not os.path.isfile(client_src_path):
        log("transport/openvpn sources not found; skipping patch.")
        return 0

    with open(push_src_path, "r", encoding="utf-8") as f:
        push_src = f.read()

    # Auto-skip as soon as upstream mihomo implements pushed comp-lzo / compress handling.
    if 'case "comp-lzo"' in push_src or 'case "compress"' in push_src or "CompLZO" in push_src:
        log("Upstream mihomo already handles pushed comp-lzo/compress; skipping patch.")
        return 0

    with open(client_src_path, "r", encoding="utf-8") as f:
        client_src = f.read()

    try:
        # 1. Patch push.go: record pushed comp-lzo / compress framing on PushReply
        push_patched = patch_once(
            push_src,
            "\t// Cipher is the single cipher pushed by the server via the \"cipher\"\n"
            "\t// option (legacy or fallback).\n"
            "\tCipher string\n",
            "\t// Cipher is the single cipher pushed by the server via the \"cipher\"\n"
            "\t// option (legacy or fallback).\n"
            "\tCipher string\n\n"
            "\t// CompLZO records pushed comp-lzo/compress framing (\"yes\" or \"off\"; empty if not pushed).\n"
            "\tCompLZO string\n",
            "push.go PushReply.Cipher",
        )

        push_patched = patch_once(
            push_patched,
            "\t\tcase \"push-continuation\":\n"
            "\t\t\tif len(fields) != 2 {\n"
            "\t\t\t\treturn nil, errors.New(\"invalid push-continuation\")\n"
            "\t\t\t}\n"
            "\t\t\tn, err := strconv.Atoi(fields[1])\n"
            "\t\t\tif err != nil || n < 0 || n > 2 {\n"
            "\t\t\t\treturn nil, fmt.Errorf(\"invalid push-continuation %q\", fields[1])\n"
            "\t\t\t}\n"
            "\t\t\treply.PushContinuation = n\n"
            "\t\t}\n",
            "\t\tcase \"push-continuation\":\n"
            "\t\t\tif len(fields) != 2 {\n"
            "\t\t\t\treturn nil, errors.New(\"invalid push-continuation\")\n"
            "\t\t\t}\n"
            "\t\t\tn, err := strconv.Atoi(fields[1])\n"
            "\t\t\tif err != nil || n < 0 || n > 2 {\n"
            "\t\t\t\treturn nil, fmt.Errorf(\"invalid push-continuation %q\", fields[1])\n"
            "\t\t\t}\n"
            "\t\t\treply.PushContinuation = n\n"
            "\t\tcase \"comp-lzo\":\n"
            "\t\t\t// Any pushed comp-lzo (yes/no/adaptive) requires the 1-byte LZO framing header.\n"
            "\t\t\treply.CompLZO = CompLzoYes\n"
            "\t\tcase \"compress\":\n"
            "\t\t\tif len(fields) == 1 {\n"
            "\t\t\t\treply.CompLZO = \"off\"\n"
            "\t\t\t} else {\n"
            "\t\t\t\tswitch strings.ToLower(strings.TrimSpace(fields[1])) {\n"
            "\t\t\t\tcase \"lzo\", \"stub\":\n"
            "\t\t\t\t\treply.CompLZO = CompLzoYes\n"
            "\t\t\t\tdefault:\n"
            "\t\t\t\t\treply.CompLZO = \"off\"\n"
            "\t\t\t\t}\n"
            "\t\t\t}\n"
            "\t\t}\n",
            "push.go switch push-continuation",
        )

        # 2. Patch client.go: track effectiveCompLZO atomically and update from PUSH_REPLY
        client_patched = patch_once(
            client_src,
            "\tlastSendNano    atomic.Int64\n"
            "\tlastReceiveNano atomic.Int64\n"
            "}\n",
            "\tlastSendNano     atomic.Int64\n"
            "\tlastReceiveNano  atomic.Int64\n"
            "\teffectiveCompLZO atomic.Bool\n"
            "}\n",
            "client.go Client struct",
        )

        client_patched = patch_once(
            client_patched,
            "\tclient.markSend()\n"
            "\tclient.markReceive()\n"
            "\tgo client.flushControlACKs()\n",
            "\tclient.effectiveCompLZO.Store(config.CompLZO == CompLzoYes)\n"
            "\tclient.markSend()\n"
            "\tclient.markReceive()\n"
            "\tgo client.flushControlACKs()\n",
            "client.go NewClient init",
        )

        client_patched = patch_once(
            client_patched,
            "\tif len(push.Prefixes) == 0 {\n"
            "\t\treturn nil, fmt.Errorf(\"openvpn push reply missing ifconfig address\")\n"
            "\t}\n"
            "\tc.push = push\n",
            "\tif len(push.Prefixes) == 0 {\n"
            "\t\treturn nil, fmt.Errorf(\"openvpn push reply missing ifconfig address\")\n"
            "\t}\n"
            "\tc.push = push\n"
            "\tif push.CompLZO != \"\" {\n"
            "\t\tc.effectiveCompLZO.Store(push.CompLZO == CompLzoYes)\n"
            "\t}\n",
            "client.go doKeyExchange push.CompLZO",
        )

        client_patched = patch_once(
            client_patched,
            "func (c *Client) WritePing(ctx context.Context) error {\n"
            "\treturn c.writeDataPacket(ctx, openVPNPingPacket, false)\n"
            "}\n",
            "func (c *Client) WritePing(ctx context.Context) error {\n"
            "\t// Match OpenVPN ping.c encrypt_sign(c, true): apply LZO framing when active.\n"
            "\treturn c.writeDataPacket(ctx, openVPNPingPacket, true)\n"
            "}\n",
            "client.go WritePing",
        )

        client_patched = patch_once(
            client_patched,
            "\tif compress && c.config.CompLZO == CompLzoYes {\n",
            "\tif compress && c.effectiveCompLZO.Load() {\n",
            "client.go writeDataPacket",
        )

        client_patched = patch_once(
            client_patched,
            "\t\tc.markReceive()\n"
            "\t\tif IsPingPacket(plain) {\n"
            "\t\t\tcontinue\n"
            "\t\t}\n"
            "\t\tif c.config.CompLZO == CompLzoYes && len(plain) > 0 {\n"
            "\t\t\treturn lzo1xDecompressSafe(plain)\n"
            "\t\t}\n"
            "\t\treturn plain, nil\n",
            "\t\tc.markReceive()\n"
            "\t\tif c.effectiveCompLZO.Load() && len(plain) > 0 {\n"
            "\t\t\tvar err error\n"
            "\t\t\tplain, err = lzo1xDecompressSafe(plain)\n"
            "\t\t\tif err != nil {\n"
            "\t\t\t\treturn nil, err\n"
            "\t\t\t}\n"
            "\t\t\tif len(plain) == 0 {\n"
            "\t\t\t\tcontinue\n"
            "\t\t\t}\n"
            "\t\t}\n"
            "\t\tif IsPingPacket(plain) {\n"
            "\t\t\tcontinue\n"
            "\t\t}\n"
            "\t\treturn plain, nil\n",
            "client.go ReadIPPacket",
        )

        client_patched = patch_once(
            client_patched,
            "\tif next.Cipher == \"\" {\n"
            "\t\tnext.Cipher = prev.Cipher\n"
            "\t}\n",
            "\tif next.Cipher == \"\" {\n"
            "\t\tnext.Cipher = prev.Cipher\n"
            "\t}\n"
            "\tif next.CompLZO == \"\" {\n"
            "\t\tnext.CompLZO = prev.CompLZO\n"
            "\t}\n",
            "client.go mergePushReply",
        )
    except ValueError as err:
        log(f"Upstream code changed ({err}); skipping patch so build stays clean.")
        return 0

    patched_mod_dir = os.path.join(tmp_dir, "mihomo")
    shutil.copytree(mihomo_dir, patched_mod_dir, symlinks=True)
    make_writable(patched_mod_dir)

    with open(os.path.join(patched_mod_dir, "transport", "openvpn", "push.go"), "w", encoding="utf-8") as f:
        f.write(push_patched)
    with open(os.path.join(patched_mod_dir, "transport", "openvpn", "client.go"), "w", encoding="utf-8") as f:
        f.write(client_patched)

    log(f"Prepared patched mihomo module copy at {patched_mod_dir}")
    print(patched_mod_dir)
    return 0


if __name__ == "__main__":
    sys.exit(main())
