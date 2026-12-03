#!/usr/bin/env python3
"""Seeds the throwaway test servers started by test-servers.sh and writes the env file the tests read.

Only for the local test servers on 127.0.0.1. Never run against a real server.
"""
import base64
import json
import sys
import urllib.error
import urllib.request

SERVER = "http://127.0.0.1:15300/"
SELFTEST = "http://127.0.0.1:15304/"
CONNECT = "http://127.0.0.1:15305/"
PNG = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGP4z8AAAAMBAQDJ/pLvAAAAAElFTkSuQmCC"


def call(base, method, path, body=None, token=None, query=""):
    req = urllib.request.Request(base + path + query, method=method,
                                 data=json.dumps(body).encode() if body is not None else None,
                                 headers={"Content-Type": "application/json",
                                          **({"Authorization": "Bearer " + token} if token else {})})
    try:
        with urllib.request.urlopen(req, timeout=30) as r:
            return json.loads(r.read() or b"{}")
    except urllib.error.HTTPError as e:
        raise SystemExit(f"{method} {path} failed: {e.code} {e.read().decode()[:300]}")


def user(base, name, password, role="USER"):
    call(base, "POST", "api/v1/users", {"username": name, "password": password, "role": role})


def token(base, name, password):
    session = call(base, "POST", "api/v1/auth/signin",
                   {"passwordCredentials": {"username": name, "password": password}})["accessToken"]
    return call(base, "POST", f"api/v1/users/{name}/personalAccessTokens", {"description": "tests"}, session)["token"]


def memo(base, tok, memo_id, content, visibility="PRIVATE", **extra):
    return call(base, "POST", "api/v1/memos", {"content": content, "visibility": visibility, **extra}, tok, f"?memoId={memo_id}")


def main(env_file, current, previous):
    # The "server": an admin (first user) and a second member, two Spaces, memos of every kind.
    user(SERVER, "tester", "test-pass-123", "ADMIN")
    t = token(SERVER, "tester", "test-pass-123")
    call(SERVER, "PATCH", "api/v1/instance/settings/MEMO_RELATED",
         {"name": "instance/settings/MEMO_RELATED", "memoRelatedSetting": {"contentLengthLimit": 1048576}}, t,
         "?updateMask=memo_related_setting.content_length_limit")
    user(SERVER, "sam", "sam-pass-123")
    s = token(SERVER, "sam", "sam-pass-123")
    for i in range(50):
        memo(SERVER, t, f"sample-{i}", f"sample memo {i} #sample")
    memo(SERVER, t, "pinned-memo", "a pinned memo")
    call(SERVER, "PATCH", "api/v1/memos/pinned-memo", {"pinned": True}, t, "?updateMask=pinned")
    memo(SERVER, t, "long-memo", "a long memo\n" + "x" * 20000)
    call(SERVER, "POST", "api/v1/attachments", {"filename": "dot.png", "type": "image/png", "content": PNG}, t, "?attachmentId=dot-image")
    memo(SERVER, t, "image-memo", "a memo with an image ![](/file/attachments/dot-image/dot.png)",
         attachments=[{"name": "attachments/dot-image"}])
    # Space "family": tester admin, sam member, a memo by sam. Space "lab": sam admin, tester member.
    call(SERVER, "POST", "api/v1/spaces", {"name": "spaces/family", "title": "Family"}, t, "?spaceId=family")
    call(SERVER, "POST", "api/v1/spaces/family/invitations", {"invitee": "users/sam", "role": "USER"}, t)
    call(SERVER, "POST", "api/v1/spaces/family/invitations/sam:accept", {}, s)
    memo(SERVER, s, "member-family-memo", "family note", "SPACE", space="spaces/family")
    call(SERVER, "POST", "api/v1/spaces", {"name": "spaces/lab", "title": "Lab"}, s, "?spaceId=lab")
    call(SERVER, "POST", "api/v1/spaces/lab/invitations", {"invitee": "users/tester", "role": "USER"}, s)
    call(SERVER, "POST", "api/v1/spaces/lab/invitations/tester:accept", {}, t)
    memo(SERVER, s, "lab-note", "lab note", "SPACE", space="spaces/lab")

    # Self-test target: one user.
    user(SELFTEST, "selftest", "selftest-pass-123", "ADMIN")
    st = token(SELFTEST, "selftest", "selftest-pass-123")

    # Connect target: a server account "owner" with memos of its own.
    user(CONNECT, "owner", "owner-pass-123", "ADMIN")
    ct = token(CONNECT, "owner", "owner-pass-123")
    memo(CONNECT, ct, "server-memo-1", "already on the server")
    memo(CONNECT, ct, "server-memo-2", "also on the server")

    env = {
        "MEMOS_TEST_URL": SERVER.rstrip("/"), "MEMOS_TEST_TOKEN": t,
        "MEMOS_TEST_USER": "tester", "MEMOS_TEST_PASSWORD": "test-pass-123",
        "MEMOS_PHONE_URL": "http://127.0.0.1:15301",
        "MEMOS_TEST_LONG_MEMO": "long-memo", "MEMOS_TEST_IMAGE_MEMO": "image-memo", "MEMOS_TEST_PINNED": "pinned-memo",
        "MEMOS_TEST_SPACE_MEMBER": "sam:sam-pass-123",
        "MEMOS_REBUILD_FROM": "http://127.0.0.1:15302", "MEMOS_REBUILD_TO": "http://127.0.0.1:15303",
        "MEMOS_SELFTEST_URL": SELFTEST.rstrip("/"), "MEMOS_SELFTEST_TOKEN": st,
        "MEMOS_RELEASE_BASE": "http://127.0.0.1:15399", "MEMOS_APP_RELEASES": "http://127.0.0.1:15399",
        "MEMOS_TEST_CURRENT": current, "MEMOS_TEST_PREVIOUS": previous,
        "MEMOS_CONNECT_URL": CONNECT.rstrip("/"), "MEMOS_CONNECT_TOKEN": ct,
    }
    with open(env_file, "w") as f:
        f.writelines(f"export {k}={v}\n" for k, v in env.items())


if __name__ == "__main__":
    main(sys.argv[1], sys.argv[2], sys.argv[3])
