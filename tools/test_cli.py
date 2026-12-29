"""Black-box checks for the KoTandem CLI using temporary generated projects."""
import argparse
import copy
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import sqlite3
import subprocess
import sys
import tempfile


ROOT = Path(__file__).resolve().parents[1]
CLI = ROOT / "kotandem-cli/build/install/kotandem-cli/bin/kotandem-cli"
PACKAGE = "dev.example.demo"
SAMPLE_CONTRACT = ROOT / "samples/user-contract/contract.json"


def clean_env(**extra):
    env = {key: value for key, value in os.environ.items() if key not in {"KOTANDEM_HOME", "KOTANDEM_TOKEN"}}
    env.update(extra)
    return env


def run(args, cwd, expected=0, env=None, timeout=120):
    result = subprocess.run(
        [str(CLI), *args], cwd=cwd, env=env if env is not None else clean_env(),
        capture_output=True, text=True, timeout=timeout,
    )
    if result.returncode != expected:
        raise AssertionError(
            f"{' '.join(args)} returned {result.returncode}, expected {expected}\n{result.stdout}\n{result.stderr}"
        )
    return result


def digests(project):
    return {
        str(path.relative_to(project)): hashlib.sha256(path.read_bytes()).hexdigest()
        for path in project.rglob("*")
        if path.is_file() and ".gradle" not in path.parts and "build" not in path.parts
        and not path.name.startswith("gradlew")
    }


def contract_digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def write_extended_contract(path):
    data = json.loads(SAMPLE_CONTRACT.read_text())

    def ref(name, nullable=False, arguments=()):
        return {"name": name, "nullable": nullable, "arguments": list(arguments)}

    def field(name, type_ref, default=False, constraints=()):
        return {"name": name, "type": type_ref, "default": default, "constraints": list(constraints)}

    dto = "io.kotandem.feature.user.contract.dto."
    data["types"].extend([
        {
            "name": dto + "UserRole",
            "kind": "enum",
            "enumValues": ["MEMBER", "ADMIN"],
        },
        {
            "name": dto + "TreeNode",
            "kind": "class",
            "fields": [
                field("children", ref("kotlin.collections.List", False, [ref(dto + "TreeNode")])),
                field("parent", ref(dto + "TreeNode", True), True),
            ],
        },
        {
            "name": dto + "OpaqueEvent",
            "kind": "signature",
            "signature": "class OpaqueEvent(val raw: String)",
        },
        {
            "name": dto + "RawHolder",
            "kind": "class",
            "fields": [
                field("value", {"name": "Some<Raw>?", "nullable": False, "arguments": [], "raw": True}),
            ],
        },
        {
            "name": dto + "KeywordFields",
            "kind": "class",
            "fields": [
                field("default", ref("kotlin.String")),
                field("class", ref("kotlin.String")),
                field("defaultField", ref("kotlin.String")),
            ],
        },
    ])
    for item in data["types"]:
        if item["name"].endswith("UpdateUserRequest"):
            item["fields"].extend([
                field("roles", ref("kotlin.collections.List", False, [ref(dto + "UserRole")]), True),
                field("labels", ref("kotlin.collections.Map", False, [ref("kotlin.String"), ref("kotlin.String")]), True),
                field("nickname", ref("kotlin.String", True), True),
            ])
    data["apis"].append({
        "api": "io.kotandem.feature.user.contract.api.UserHttpApi",
        "methods": [{
            "method": "getUser",
            "route": "user_http_api.get_user",
            "streaming": False,
            "anonymous": False,
            "readOnly": True,
            "idempotent": False,
            "roles": [],
            "permissions": [],
            "parameters": [
                {"name": "id", "type": ref("kotlin.String"), "constraints": [], "binding": "path"},
                {"name": "fields", "type": ref("kotlin.String", True), "constraints": [], "binding": "query"},
            ],
            "returns": ref(dto + "UserDto"),
            "httpMethod": "GET",
            "httpPath": "/users/{id}",
            "response": "io.kotandem.contract.response.StandardResponseCodec",
            "apiVersion": "v1",
            "deprecatedSince": "1.2.0",
            "deprecatedReplacement": "getUserV2",
        }],
    })
    path.write_text(json.dumps(data, indent=2) + "\n")


def check_openapi_references(document):
    assert document["openapi"].startswith("3.1.")
    schemas = document["components"]["schemas"]

    def walk(value, path):
        if isinstance(value, dict):
            ref = value.get("$ref")
            if ref is not None:
                assert ref.startswith("#/components/schemas/"), (path, ref)
                assert ref.split("/")[-1] in schemas, (path, ref)
            for key, child in value.items():
                walk(child, f"{path}.{key}")
        elif isinstance(value, list):
            for index, child in enumerate(value):
                walk(child, f"{path}[{index}]")

    operation_ids = set()
    for api_path, item in document["paths"].items():
        assert api_path.startswith("/")
        placeholders = set(re.findall(r"\{([^}]+)\}", api_path))
        for verb, operation in item.items():
            assert verb in {"get", "post", "put", "patch", "delete"}
            assert operation["operationId"] not in operation_ids
            operation_ids.add(operation["operationId"])
            path_parameters = {
                parameter["name"] for parameter in operation.get("parameters", [])
                if parameter["in"] == "path"
            }
            assert placeholders == path_parameters, api_path
            walk(operation, api_path)
    for name, schema in schemas.items():
        assert name
        walk(schema, name)


def init_project(parent, name="demo", package=PACKAGE):
    result = run(["init", name, "--package", package], parent, env=clean_env(KOTANDEM_HOME=str(ROOT)))
    project = parent / name
    assert (project / ".kotandem-home").read_text().strip() == str(ROOT)
    assert "Created" in result.stdout
    return project


def check_feature(project):
    base = project / "contract/src/commonMain/kotlin/dev/example/demo/contract"
    api = base / "api/UserApi.kt"
    dto = base / "dto/UserDto.kt"
    service = project / "server/src/commonMain/kotlin/dev/example/demo/server/service/UserService.kt"
    first = run(["generate", "feature", "user"], project)
    assert api.is_file() and dto.is_file() and service.is_file()
    assert "Class Name: UserApi" in api.read_text()
    build = (project / "build.gradle.kts").read_text()
    assert 'api = "dev.example.demo.contract.api.UserApi"' in build
    assert 'bind("user", "dev.example.demo.server.service.UserService"' in build
    main = (project / "server/src/nativeMain/kotlin/dev/example/demo/server/bootstrap/Main.kt").read_text()
    assert "import dev.example.demo.server.routing.bindUserApi" in main
    assert "bindUserApi { services[userKey] }" in main
    assert "Created:" in first.stdout
    before = digests(project)
    repeat = run(["generate", "feature", "user"], project)
    assert "Unchanged:" in repeat.stdout and digests(project) == before
    for name in ("User", "user-name", "../user", "class"):
        run(["generate", "feature", name], project, expected=2)
    original = api.read_text()
    api.write_text(original + "\n// local edit\n")
    conflict = run(["generate", "feature", "user"], project, expected=1)
    assert "Refusing to overwrite" in conflict.stderr
    assert api.read_text().endswith("// local edit\n")
    api.write_text(original)


def check_symlink_escape(parent):
    project = init_project(parent, "escape")
    api = project / "contract/src/commonMain/kotlin/dev/example/demo/contract/api"
    outside = parent / "outside-api"
    shutil.move(str(api), outside)
    api.symlink_to(outside, target_is_directory=True)
    result = run(["generate", "feature", "escape"], project, expected=1)
    assert "symbolic link" in result.stderr
    assert not (outside / "EscapeApi.kt").exists()
    assert not (project / "server/src/commonMain/kotlin/dev/example/demo/server/service/EscapeService.kt").exists()


def check_repository(project, parent):
    first = run(["generate", "repository", "User"], project)
    folder = project / "server/src/commonMain/kotlin/dev/example/demo/server/persistence"
    entity = folder / "UserEntity.kt"
    repository = folder / "UserRepository.kt"
    assert "@Entity(table = \"users\", schema = \"kotandem\")" in entity.read_text()
    assert "@Writable val name: String" in entity.read_text()
    assert "@Repository(UserEntity::class)" in repository.read_text()
    build = (project / "build.gradle.kts").read_text()
    assert 'repositories(project(":server"), "dev.example.demo.server.persistence")' in build
    assert 'if (role == "server") implementation("io.kotandem:kotandem-data:' in build
    assert "Created:" in first.stdout
    before = digests(project)
    repeat = run(["generate", "repository", "User"], project)
    assert "Unchanged:" in repeat.stdout and digests(project) == before
    for name in ("user", "../User", "User-name"):
        run(["generate", "repository", name], project, expected=2)
    empty = parent / "not-a-project"
    empty.mkdir()
    failure = run(["generate", "repository", "User"], empty, expected=1)
    assert "KoTandem project" in failure.stderr
    assert not (empty / "src").exists()


def check_migration(project):
    first = run(["migration", "create", "add_user_email"], project)
    sql = project / "server/sql/001_add_user_email.sql"
    text = sql.read_text()
    assert text.lstrip().splitlines()[-1].strip() == "COMMIT;"
    assert "BEGIN;" in text and "CREATE SCHEMA IF NOT EXISTS kotandem;" in text
    build = (project / "build.gradle.kts").read_text()
    assert 'migrations(project(":server"), "dev.example.demo.server.migration")' in build
    assert "Created:" in first.stdout
    duplicate = run(["migration", "create", "add_user_email"], project, expected=1)
    assert "already exists" in duplicate.stderr and not (project / "server/sql/002_add_user_email.sql").exists()
    run(["migration", "create", "add_user_phone"], project)
    assert (project / "server/sql/002_add_user_phone.sql").is_file()
    for name in ("add-user", "../add_user", "001_bad", "Add_User"):
        run(["migration", "create", name], project, expected=2)
    assert sorted(path.name for path in (project / "server/sql").iterdir()) == [
        "001_add_user_email.sql", "002_add_user_phone.sql",
    ]


def check_doctor(project, parent):
    secret = "cli-doctor-secret-value-0123456789"
    env = clean_env(KOTANDEM_TOKEN=secret)
    healthy = run(["doctor"], project, env=env)
    assert "PASS sdk:" in healthy.stdout and "PASS structure:" in healthy.stdout
    assert "PASS sql:" in healthy.stdout and "Doctor summary:" in healthy.stdout
    assert secret not in healthy.stdout + healthy.stderr

    local = project / "config/application-local.yaml"
    local.write_text("kotandem:\n  auth:\n    token: " + secret + "\n")
    leaked = run(["doctor"], project, expected=1, env=env)
    assert "value hidden" in leaked.stdout
    assert secret not in leaked.stdout + leaked.stderr
    local.unlink()

    (project / "config/application.yaml").write_text(
        "kotandem:\n  server:\n    port: not-a-number\n  redis:\n    profileInvalidation: invalid\n"
    )
    bad_config = run(["doctor"], project, expected=1, env=env)
    assert "server.port" in bad_config.stdout
    assert "redis.profileInvalidation" in bad_config.stdout
    (project / "config/application.yaml").write_text(
        "kotandem:\n  application:\n    environment: development\n"
        "  server:\n    host: 127.0.0.1\n    port: 8080\n    maxRequestBytes: 65536\n"
        "  auth:\n    token: ${KOTANDEM_TOKEN}\n"
    )

    empty = parent / "doctor-empty"
    empty.mkdir()
    missing = run(["doctor"], empty, expected=1)
    assert "FAIL structure:" in missing.stdout

    gap = init_project(parent, "dynamic")
    run(["migration", "create", "first"], gap)
    (gap / "server/sql/003_gap.sql").write_text("BEGIN;\nCREATE SCHEMA IF NOT EXISTS kotandem;\nCOMMIT;\n")
    broken = run(["doctor"], gap, expected=1)
    assert "not contiguous" in broken.stdout


def check_dev_usage():
    help_result = run(["--help"], ROOT)
    assert "generate feature" in help_result.stdout and "migration create" in help_result.stdout
    for command in (
        "migration status", "migration preview", "inspect SELECTOR", "openapi",
        "sdk", "--database",
    ):
        assert command in help_result.stdout, command
    dev_help = run(["dev", "--help"], ROOT)
    assert "--once" in dev_help.stdout and "linkDebugExecutable" in dev_help.stdout
    run(["dev", "--unknown"], ROOT, expected=2)
    run(["dev", "--task", "bad;task"], ROOT, expected=2)


def check_inspect(project, parent):
    contract = ROOT / "samples/user-contract/contract.json"
    preview = run(["inspect", "v1.user.get", "--contract", str(contract)], project)
    text = preview.stdout
    assert "v1.user.get" in text and "getUser" in text
    assert "authenticated" in text and "readOnly" in text
    assert "constraint: length(min=1, max=64)" in text
    assert "constraint: not_blank" in text
    assert "returns: io.kotandem.feature.user.contract.dto.UserDto" in text
    assert "Types:" in text and "username: kotlin.String" in text

    payload = json.loads(
        run(["inspect", "v1.user.get", "--json", "--contract", str(contract)], project).stdout
    )
    assert payload["format"] == "kotandem-inspect" and payload["version"] == 1
    assert payload["selection"] == {"kind": "route", "value": "v1.user.get"}
    assert len(payload["apis"]) == 1 and payload["apis"][0]["api"].endswith(".UserApi")
    method = payload["apis"][0]["methods"][0]
    assert method["readOnly"] is True and method["anonymous"] is False
    assert method["parameters"][0]["name"] == "id"
    assert method["parameters"][0]["constraints"][0] == {"kind": "length", "minimum": 1, "maximum": 64}
    assert payload["types"][0]["name"].endswith(".UserDto")
    assert any(
        field["name"] == "avatar" and field["type"]["nullable"] is True
        for field in payload["types"][0]["fields"]
    )

    api = json.loads(run(["inspect", "UserApi", "--json", "--contract", str(contract)], project).stdout)
    assert api["selection"] == {"kind": "api", "value": "UserApi"}
    assert [method["route"] for method in api["apis"][0]["methods"]] == [
        "v1.user.get", "v1.user.update",
    ]
    method = json.loads(
        run(["inspect", "updateUser", "--json", "--contract", str(contract)], project).stdout
    )
    assert method["selection"]["kind"] == "method"
    assert method["apis"][0]["methods"][0]["idempotent"] is True

    local = run(["inspect", "v1.greeting.hello"], project)
    assert "GreetingApi" in local.stdout and "name: kotlin.String" in local.stdout
    local_json = json.loads(
        run(["inspect", "dev.example.demo.contract.api.GreetingApi", "--json"], project).stdout
    )
    assert local_json["contract"] == "contract/contract.json"
    assert local_json["selection"]["kind"] == "api"

    missing = run(["inspect", "v1.user.missing", "--contract", str(contract)], project, expected=1)
    assert "No contract route" in missing.stderr
    run(["inspect"], project, expected=2)
    run(["inspect", "v1.user.get", "--contract"], project, expected=2)
    run(["inspect", "v1.user.get", "--contract", str(parent / "missing.json")], project, expected=1)
    bad = parent / "bad-contract.json"
    bad.write_text("{")
    malformed = run(["inspect", "v1.user.get", "--contract", str(bad)], project, expected=1)
    assert "not valid JSON" in malformed.stderr
    bad.write_text('{"format":"other","version":1}')
    unsupported = run(["inspect", "v1.user.get", "--contract", str(bad)], project, expected=1)
    assert "unsupported contract manifest format" in unsupported.stderr


def write_variant(parent, name, mutate):
    data = json.loads(SAMPLE_CONTRACT.read_text())
    mutate(data)
    path = parent / name
    path.write_text(json.dumps(data, indent=2) + "\n")
    return path


def check_openapi(project, parent):
    baseline = contract_digest(SAMPLE_CONTRACT)
    work = parent / "openapi-check"
    work.mkdir()
    printed = run(["openapi", "--contract", str(SAMPLE_CONTRACT)], work)
    document = json.loads(printed.stdout)
    check_openapi_references(document)
    assert document["openapi"].startswith("3.1.")
    assert document["x-kotandem-manifest"] == {"format": "kotandem-contract-manifest", "version": 1}
    paths = document["paths"]
    assert list(paths) == sorted(paths) and "/rpc/v1.user.get" in paths
    operation = paths["/rpc/v1.user.get"]["post"]
    assert operation["x-kotandem-api"].endswith(".UserApi")
    assert operation["x-kotandem-method"] == "getUser"
    assert operation["x-kotandem-route"] == "v1.user.get"
    assert operation["x-kotandem-transport"] == "rpc"
    assert operation["x-kotandem-policy"] == {
        "anonymous": False, "readOnly": True, "idempotent": False, "streaming": False,
        "roles": [], "permissions": [],
    }
    body = operation["requestBody"]["content"]["application/json"]["schema"]
    assert body["required"] == ["id"]
    identifier = body["properties"]["id"]
    assert identifier["minLength"] == 1 and identifier["maxLength"] == 64
    assert {"kind": "length", "minimum": 1, "maximum": 64} in identifier["x-kotandem-constraints"]
    assert {"kind": "not_blank"} in identifier["x-kotandem-constraints"]
    response = operation["responses"]["200"]["content"]["application/json"]["schema"]
    assert response["$ref"] == "#/components/schemas/io.kotandem.feature.user.contract.dto.UserDto"
    assert "requestBody" not in paths["/rpc/v1.auth.logout"]["post"]
    assert "/rpc/v1.user.observe" not in paths
    assert paths["/events/v1.user.observe"]["get"]["x-kotandem-policy"]["streaming"] is True
    assert paths["/sync/v1.user.observe"]["get"]["x-kotandem-transport"] == "websocket"
    assert paths["/rpc/v1.auth.revoke"]["post"]["x-kotandem-policy"]["roles"] == ["admin"]
    schemas = document["components"]["schemas"]
    assert list(schemas) == sorted(schemas)
    session = schemas["io.kotandem.feature.user.contract.dto.SessionTokens"]
    assert session["type"] == "object" and session["additionalProperties"] is False
    assert session["required"] == ["accessToken", "refreshToken", "userId"]
    user = schemas["io.kotandem.feature.user.contract.dto.UserDto"]
    assert user["required"] == ["id", "username"]
    assert user["properties"]["avatar"]["x-kotandem-has-default"] is True
    assert {"type": "null"} in user["properties"]["avatar"]["anyOf"]

    out = work / "openapi.json"
    written = run(["openapi", "--contract", str(SAMPLE_CONTRACT), "--out", str(out)], work)
    assert "Wrote OpenAPI 3.1 document" in written.stdout
    first = out.read_text()
    assert json.loads(first) == document
    run(["openapi", "--contract", str(SAMPLE_CONTRACT), "--out", str(out)], work)
    assert out.read_text() == first
    checked = run(["openapi", "--contract", str(SAMPLE_CONTRACT), "--out", str(out), "--check"], work)
    assert "up to date" in checked.stdout
    out.write_text(first + "\n")
    stale = run(
        ["openapi", "--contract", str(SAMPLE_CONTRACT), "--out", str(out), "--check"], work, expected=1
    )
    assert "out of date" in stale.stderr and out.read_text() == first + "\n"
    out.write_text(first)
    missing = work / "absent-openapi.json"
    absent = run(
        ["openapi", "--contract", str(SAMPLE_CONTRACT), "--out", str(missing), "--check"], work, expected=1
    )
    assert "missing" in absent.stderr and not missing.exists()

    baseline_copy = work / "baseline.json"
    baseline_copy.write_bytes(SAMPLE_CONTRACT.read_bytes())
    digest = contract_digest(baseline_copy)
    refused = run(
        ["openapi", "--contract", str(baseline_copy), "--out", str(baseline_copy)], work, expected=1
    )
    assert "Refusing to overwrite the contract manifest" in refused.stderr
    assert contract_digest(baseline_copy) == digest

    duplicate = write_variant(
        work, "duplicate.json",
        lambda data: data["apis"][0]["methods"].append(copy.deepcopy(data["apis"][0]["methods"][0])),
    )
    duplicate_result = run(["openapi", "--contract", str(duplicate)], work, expected=1)
    assert "duplicate route" in duplicate_result.stderr
    missing_field = write_variant(
        work, "missing-field.json", lambda data: data["apis"][0]["methods"][0].pop("route")
    )
    missing_field_result = run(["openapi", "--contract", str(missing_field)], work, expected=1)
    assert "missing string" in missing_field_result.stderr
    secret = "openapi-invalid-secret-0123456789"

    def poison_type(data):
        data["types"][0]["fields"][0]["type"]["name"] = secret

    unknown_type = write_variant(work, "unknown-type.json", poison_type)
    unknown = run(["openapi", "--contract", str(unknown_type)], work, expected=1)
    assert "unknown type reference" in unknown.stderr
    assert secret not in unknown.stdout + unknown.stderr

    def poison_format(data):
        data["format"] = secret

    bad_format = write_variant(work, "bad-format.json", poison_format)
    format_result = run(["openapi", "--contract", str(bad_format)], work, expected=1)
    assert "unsupported contract manifest format" in format_result.stderr
    assert secret not in format_result.stdout + format_result.stderr
    version = write_variant(work, "bad-version.json", lambda data: data.__setitem__("version", 2))
    version_result = run(["openapi", "--contract", str(version)], work, expected=1)
    assert "unsupported contract manifest version" in version_result.stderr

    run(["openapi", "--contract", "missing.json"], work, expected=1)
    run(["openapi", "--contract"], work, expected=2)
    run(["openapi", "--check"], work, expected=2)
    run(["openapi", "--contract", str(SAMPLE_CONTRACT), "--bogus"], work, expected=2)

    extended = work / "extended.json"
    write_extended_contract(extended)
    extended_doc = json.loads(run(["openapi", "--contract", str(extended)], work).stdout)
    check_openapi_references(extended_doc)
    http = extended_doc["paths"]["/users/{id}"]["get"]
    assert http["x-kotandem-transport"] == "http"
    assert http["x-kotandem-response-codec"].endswith(".StandardResponseCodec")
    success = http["responses"]["200"]["content"]["application/json"]["schema"]
    assert success["properties"]["code"]["const"] == 0
    assert success["properties"]["data"]["$ref"].endswith("UserDto")
    assert "400" in http["responses"] and "default" not in http["responses"]
    assert [parameter["name"] for parameter in http["parameters"]] == ["id", "fields"]
    assert http["parameters"][0]["in"] == "path" and http["parameters"][0]["required"] is True
    assert http["parameters"][1]["in"] == "query" and http["parameters"][1]["required"] is False
    dto = "io.kotandem.feature.user.contract.dto."
    extended_schemas = extended_doc["components"]["schemas"]
    assert extended_schemas[dto + "UserRole"] == {
        "type": "string", "enum": ["ADMIN", "MEMBER"], "x-kotandem-kind": "enum",
    }
    tree = extended_schemas[dto + "TreeNode"]
    tree_ref = "#/components/schemas/" + dto + "TreeNode"
    assert tree["properties"]["children"]["items"]["$ref"] == tree_ref
    assert tree["properties"]["parent"]["anyOf"][0]["$ref"] == tree_ref
    assert {"type": "null"} in tree["properties"]["parent"]["anyOf"]
    assert extended_schemas[dto + "OpaqueEvent"]["type"] == "object"
    assert "signature" in extended_schemas[dto + "OpaqueEvent"]["description"]
    assert extended_schemas[dto + "RawHolder"]["properties"]["value"]["type"] == "object"
    request = extended_schemas["io.kotandem.feature.user.contract.request.UpdateUserRequest"]
    assert request["properties"]["roles"]["type"] == "array"
    assert request["properties"]["roles"]["items"]["$ref"].endswith("UserRole")
    assert request["properties"]["labels"]["additionalProperties"] == {"type": "string"}
    assert {"type": "null"} in request["properties"]["nickname"]["anyOf"]
    assert "roles" not in request["required"]
    assert contract_digest(SAMPLE_CONTRACT) == baseline


def check_sdk(project, parent):
    baseline = contract_digest(SAMPLE_CONTRACT)
    work = parent / "sdk-check"
    work.mkdir()
    ts_dir = work / "typescript"
    ts_command = ["sdk", "--contract", str(SAMPLE_CONTRACT), "--language", "typescript", "--out", str(ts_dir)]
    created = run(ts_command, work)
    assert "Created:" in created.stdout and "kotandem-client.ts" in created.stdout
    ts_file = ts_dir / "kotandem-client.ts"
    text = ts_file.read_text()
    assert "export function createKoTandemFetchTransport" in text
    assert "export class KotandemHttpError extends Error" in text
    assert "const kotandemRouteMetadata" in text
    assert "options.webSocket" in text and "socket.close()" in text
    assert "export interface SessionTokens" in text
    assert '"accessToken": string;' in text
    assert "export interface UserDto" in text
    assert '"avatar"?: string | null;' in text
    assert "export type RpcRoute =" in text and '"v1.user.get"' in text
    assert "export interface UserApiClient" in text
    assert "getUser(request: UserApiGetUserRequest, options?: KotandemCallOptions): Promise<UserDto>;" in text
    assert "export interface KotandemTransport" in text
    assert "export function createUserApiClient(transport: KotandemTransport): UserApiClient" in text
    assert 'transport.stream<UserDto>("v1.user.observe", request, options)' in text
    assert "Policy: anonymous, read-write, non-idempotent, unary." in text
    assert "Roles: admin; permissions: none." in text
    first = ts_file.read_bytes()
    assert "Unchanged:" in run(ts_command, work).stdout
    assert ts_file.read_bytes() == first
    other_ts = work / "typescript-again"
    run(["sdk", "--contract", str(SAMPLE_CONTRACT), "--language", "typescript", "--out", str(other_ts)], work)
    assert (other_ts / "kotandem-client.ts").read_bytes() == first
    assert "up to date" in run(ts_command + ["--check"], work).stdout
    ts_file.write_text(text + "\n// local edit\n")
    edited = ts_file.read_text()
    stale = run(ts_command + ["--check"], work, expected=1)
    assert "out of date" in stale.stderr and ts_file.read_text() == edited
    conflict = run(ts_command, work, expected=1)
    assert "different content" in conflict.stderr and "--force" in conflict.stderr
    assert ts_file.read_text() == edited
    (ts_dir / "keep.txt").write_text("keep")
    run(ts_command + ["--force"], work)
    assert ts_file.read_text() == text and (ts_dir / "keep.txt").read_text() == "keep"
    assert "up to date" in run(ts_command + ["--check"], work).stdout

    link_dir = work / "symlink-ts"
    link_dir.mkdir()
    outside = work / "outside.ts"
    outside.write_text("outside stays")
    (link_dir / "kotandem-client.ts").symlink_to(outside)
    blocked = run(
        ["sdk", "--contract", str(SAMPLE_CONTRACT), "--language", "typescript", "--out", str(link_dir), "--force"],
        work, expected=1,
    )
    assert "symbolic link" in blocked.stderr
    assert outside.read_text() == "outside stays"

    swift_dir = work / "swift"
    swift_command = ["sdk", "--contract", str(SAMPLE_CONTRACT), "--language", "swift", "--out", str(swift_dir)]
    run(swift_command, work)
    swift_file = swift_dir / "KotandemClient.swift"
    swift_text = swift_file.read_text()
    assert "public struct UserDto: Codable, Equatable, Hashable, Sendable" in swift_text
    assert "public var avatar: String?" in swift_text
    assert "public protocol AccountApiClient" in swift_text
    assert "func login(request: AccountApiLoginRequest) async throws -> SessionTokens" in swift_text
    assert "func observeUser(request: UserUpdatesObserveUserRequest) async throws -> AsyncThrowingStream<UserDto, Error>" in swift_text
    assert "public protocol KotandemTransport" in swift_text
    assert "public final class KotandemURLSessionTransport" in swift_text
    assert "public final class KotandemClient" in swift_text
    assert "webSocketTask" in swift_text and "useWebSocket" in swift_text
    assert "public final class UserApiClientAdapter" in swift_text
    assert "import Foundation" in swift_text
    assert "private enum CodingKeys: String, CodingKey" in swift_text
    swift_first = swift_file.read_bytes()
    assert "Unchanged:" in run(swift_command, work).stdout
    assert swift_file.read_bytes() == swift_first

    extended = work / "extended.json"
    write_extended_contract(extended)
    extended_ts_dir = work / "extended-ts"
    run(
        ["sdk", "--contract", str(extended), "--language", "typescript", "--out", str(extended_ts_dir)],
        work,
    )
    extended_ts = (extended_ts_dir / "kotandem-client.ts").read_text()
    assert 'export type UserRole = "ADMIN" | "MEMBER";' in extended_ts
    assert '"roles"?: Array<UserRole>;' in extended_ts
    assert '"labels"?: Record<string, string>;' in extended_ts
    assert '"nickname"?: string | null;' in extended_ts
    assert '"children": Array<TreeNode>;' in extended_ts
    assert '"parent"?: TreeNode | null;' in extended_ts
    assert "export type OpaqueEvent = { [key: string]: unknown };" in extended_ts
    assert '"user_http_api.get_user"' in extended_ts
    assert "@deprecated Deprecated since 1.2.0; use getUserV2." in extended_ts
    extended_swift_dir = work / "extended-swift"
    run(
        ["sdk", "--contract", str(extended), "--language", "swift", "--out", str(extended_swift_dir)],
        work,
    )
    extended_swift = (extended_swift_dir / "KotandemClient.swift").read_text()
    assert "public enum UserRole: String, Codable, Equatable, Hashable, Sendable" in extended_swift
    assert 'case ADMIN = "ADMIN"' in extended_swift
    assert "public final class TreeNode: Codable {" in extended_swift
    assert "public struct KeywordFields" in extended_swift
    assert 'case classField = "class"' in extended_swift
    assert 'case defaultField = "default"' in extended_swift
    assert "public var defaultField_2: String" in extended_swift
    assert "public struct RawHolder: Codable" in extended_swift
    assert "public var value: KotandemUnknownValue" in extended_swift
    assert "public struct KotandemUnknownValue" in extended_swift
    assert "func getUser(request: UserHttpApiGetUserRequest) async throws -> UserDto" in extended_swift
    assert "@available(*, deprecated, message: \"Deprecated since 1.2.0; use getUserV2\")" in extended_swift

    bad_data = json.loads(extended.read_text())
    malicious = 'evil"; print("pwned") //'
    for item in bad_data["types"]:
        if item["name"].endswith("KeywordFields"):
            item["fields"][0]["name"] = malicious
    bad_identifier = work / "bad-identifier.json"
    bad_identifier.write_text(json.dumps(bad_data))
    rejected = run(
        ["sdk", "--contract", str(bad_identifier), "--language", "typescript", "--out", str(work / "bad-ts")],
        work, expected=1,
    )
    assert "ASCII identifier" in rejected.stderr
    assert "evil" not in rejected.stdout + rejected.stderr
    assert not (work / "bad-ts" / "kotandem-client.ts").exists()

    run(["sdk", "--contract", str(SAMPLE_CONTRACT), "--out", str(work / "missing-language")], work, expected=2)
    run(
        ["sdk", "--contract", str(SAMPLE_CONTRACT), "--language", "python", "--out", str(work / "bad-language")],
        work, expected=2,
    )
    run(["sdk", "--contract", str(SAMPLE_CONTRACT), "--language", "swift"], work, expected=2)
    run([
        "sdk", "--contract", str(SAMPLE_CONTRACT), "--language", "swift",
        "--out", str(work / "conflict-flags"), "--check", "--force",
    ], work, expected=2)
    run([
        "sdk", "--contract", str(work / "missing.json"), "--language", "swift",
        "--out", str(work / "missing-contract"),
    ], work, expected=1)
    assert contract_digest(SAMPLE_CONTRACT) == baseline


def check_migration_tools(project, parent):
    status = run(["migration", "status"], project)
    assert "001_add_user_email.sql" in status.stdout and "sha256=" in status.stdout
    assert "contiguous" in status.stdout and "next version 003" in status.stdout
    assert "SKIP migration.database" in status.stdout
    status_json = json.loads(run(["migration", "status", "--json"], project).stdout)
    assert status_json["format"] == "kotandem-migration-status" and status_json["version"] == 1
    assert status_json["contiguous"] is True and status_json["next_version"] == 3
    assert [entry["version"] for entry in status_json["migrations"]] == [1, 2]
    assert len(status_json["migrations"][0]["sha256"]) == 64
    assert status_json["database"]["status"] == "SKIP"
    assert status_json["database"]["connected"] is False
    assert status_json["database"]["requested"] is False

    secret = "postgresql://soak:soak-secret-0123456789@127.0.0.1:1/missing"
    env = clean_env(KOTANDEM_POSTGRES=secret)
    connected = run(["migration", "status", "--connect", "--json"], project, env=env)
    connected_json = json.loads(connected.stdout)
    assert connected_json["database"]["status"] == "SKIP"
    assert connected_json["database"]["requested"] is True
    assert connected_json["database"]["configured"] is True
    assert "environment KOTANDEM_POSTGRES" in connected_json["database"]["sources"]
    assert secret not in connected.stdout + connected.stderr
    human = run(["migration", "status", "--connect"], project, env=env)
    assert "SKIP migration.database" in human.stdout
    assert "KOTANDEM_POSTGRES" in human.stdout
    assert secret not in human.stdout + human.stderr

    preview = run(["migration", "preview"], project)
    assert "dangerous operations: none detected" in preview.stdout
    assert "SKIP migration.database" in preview.stdout
    preview_json = json.loads(run(["migration", "preview", "001", "--json"], project).stdout)
    assert preview_json["format"] == "kotandem-migration-preview"
    assert len(preview_json["migrations"]) == 1
    assert preview_json["migrations"][0]["version"] == 1
    assert preview_json["migrations"][0]["format_errors"] == []
    assert preview_json["migrations"][0]["dangerous_operations"] == []
    assert "sql" not in preview_json["migrations"][0]
    sql_preview = run(["migration", "preview", "add_user_email", "--sql"], project)
    assert "sql:" in sql_preview.stdout and "BEGIN;" in sql_preview.stdout
    run(["migration", "preview", "999"], project, expected=1)
    run(["migration", "status", "--bad"], project, expected=2)
    run(["migration", "preview", "../outside"], project, expected=2)

    gap = init_project(parent, "gap-status")
    run(["migration", "create", "first"], gap)
    (gap / "server/sql/003_gap.sql").write_text(
        "BEGIN;\nCREATE SCHEMA IF NOT EXISTS kotandem;\nCOMMIT;\n"
    )
    gap_json = run(["migration", "status", "--json"], gap, expected=1)
    gap_payload = json.loads(gap_json.stdout)
    assert gap_payload["contiguous"] is False and gap_payload["next_version"] is None
    assert any("not contiguous" in problem for problem in gap_payload["problems"])
    gap_human = run(["migration", "status"], gap, expected=1)
    assert "not contiguous" in gap_human.stdout

    danger = init_project(parent, "danger-preview")
    run(["migration", "create", "first"], danger)
    sql = danger / "server/sql/001_first.sql"
    sql.write_text(
        "BEGIN;\n"
        "DROP TABLE kotandem.users;\n"
        "DELETE FROM kotandem.users;\n"
        "UPDATE kotandem.users SET username = 'x';\n"
        "COMMIT;\n"
    )
    danger_json = json.loads(run(["migration", "preview", "--json"], danger).stdout)
    dangers = danger_json["migrations"][0]["dangerous_operations"]
    assert any("DROP TABLE" in entry for entry in dangers)
    assert any("DELETE without WHERE" in entry for entry in dangers)
    assert any("UPDATE without WHERE" in entry for entry in dangers)
    assert danger_json["migrations"][0]["format_errors"] == []
    danger_human = run(["migration", "preview"], danger)
    assert "WARN dangerous operation" in danger_human.stdout and "DROP TABLE" in danger_human.stdout
    database = run(["doctor", "--database"], danger)
    assert "WARN migration.dangerous" in database.stdout and "DROP TABLE" in database.stdout
    assert "SKIP database-connection" in database.stdout
    with_sql = run(["migration", "preview", "first", "--sql"], danger)
    assert "sql:" in with_sql.stdout and "DROP TABLE" in with_sql.stdout

    sql.write_text("BEGIN;\nCREATE TABLE kotandem.t (id text);\n")
    broken = run(["migration", "preview"], danger, expected=1)
    assert "FAIL format" in broken.stdout and "COMMIT" in broken.stdout
    doctor_broken = run(["doctor", "--database"], danger, expected=1)
    assert "FAIL migration.format" in doctor_broken.stdout
    assert "SKIP database-connection" in doctor_broken.stdout


def check_database_preflight(parent):
    project = init_project(parent, "database-doctor")
    local = project / "config/application-local.yaml"
    secret = "database-preflight-secret-0123456789"
    local.write_text(
        "kotandem:\n  datasource:\n    default:\n      host: db.internal\n"
        "      password: ${KOTANDEM_PG_PASSWORD}\n"
    )
    env = clean_env(KOTANDEM_PG_PASSWORD=secret, KOTANDEM_TOKEN="preflight-token-value")
    result = run(["doctor", "--database"], project, env=env)
    assert "PASS database-config" in result.stdout
    assert "config/application-local.yaml" in result.stdout
    assert "kotandem.datasource.default.host" in result.stdout
    assert "KOTANDEM_PG_PASSWORD" in result.stdout
    assert "SKIP database-connection" in result.stdout
    assert "SKIP migration.sequence" in result.stdout
    assert secret not in result.stdout + result.stderr
    connection_secret = "postgresql://soak:connection-secret-0123456789@127.0.0.1:1/missing"
    env = clean_env(KOTANDEM_POSTGRES=connection_secret)
    result = run(["doctor", "--database"], project, env=env)
    assert "PASS database-config" in result.stdout
    assert "environment KOTANDEM_POSTGRES" in result.stdout
    assert "SKIP database-connection" in result.stdout
    assert connection_secret not in result.stdout + result.stderr
    assert "postgresql://" not in result.stdout + result.stderr


def check_soak_help():
    command = [sys.executable, str(ROOT / "tools/test_soak.py")]
    result = subprocess.run(
        [*command, "--help"],
        cwd=ROOT, env=clean_env(), capture_output=True, text=True, timeout=30,
    )
    assert result.returncode == 0, result.stderr
    assert "--storage" in result.stdout and "--sample-interval" in result.stdout
    assert "RSS" in result.stdout and "rss_kib" in result.stdout
    assert all(flag in result.stdout for flag in ("--executable", "--history-trigger", "--pairs-per-second"))
    for args, message in (
        (["--executable", str(ROOT)], "Expected an executable backend file"),
        (["--storage", "memory", "--history-trigger", "012"], "--history-trigger requires PostgreSQL storage"),
        (["--pairs-per-second", "0"], "--pairs-per-second must be positive"),
        (["--pause", "1", "--pairs-per-second", "2"], "--pause"),
        (["--accounts", "31"], "--accounts requires 1..30"),
        (["--auth-schema", "013"], "--auth-schema requires --accounts"),
        (["--refresh-seconds", "1"], "--refresh-seconds requires --accounts"),
        (["--accounts", "2", "--refresh-seconds", "721"], "1..720 seconds"),
        (["--accounts", "1", "--hot-percent", "80"], "at least two accounts"),
        (["--accounts", "4", "--hot-percent", "100"], "--hot-percent requires 1..99"),
        (["--storage", "memory", "--accounts", "2"], "require PostgreSQL storage"),
        (["--storage", "memory", "--pool-size", "2"], "--pool-size requires PostgreSQL storage"),
        (["--hours", "inf"], "Require positive hours"),
        (["--sample-interval", "nan"], "Require positive hours"),
        (["--gc-trigger-percent", "50"], "--gc-trigger-percent requires 51..100"),
        (["--rust-workers", "0"], "--rust-workers"),
        (["--rust-workers", "2"], "--rust-workers requires --executable or --compare-native"),
        (["--pool-size", "0"], "--pool-size requires 1..256"),
        (["--malloc-arenas", "2"], "--malloc-arenas requires a Linux target"),
    ):
        invalid = subprocess.run(
            [*command, "macosArm64", *args], cwd=ROOT, env=clean_env(), capture_output=True, text=True, timeout=30,
        )
        assert invalid.returncode == 2 and message in invalid.stderr


def check_full_feature(project):
    command = ["generate", "feature", "product", "--full"]
    assert "Created:" in run(command, project).stdout
    service = project / "server/src/commonMain/kotlin/dev/example/mobile/server/service/ProductService.kt"
    migration = project / "server/sql/003_create_products.sql"
    before = digests(project)
    repeat = run(command, project)
    assert "Unchanged:" in repeat.stdout and digests(project) == before
    for path, marker in ((service, "//"), (migration, "--")):
        original = path.read_text()
        path.write_text(original + f"\n{marker} local edit\n")
        edited = digests(project)
        rejected = run(command, project, expected=1)
        assert path.name in rejected.stderr and digests(project) == edited
        path.write_text(original)

    database = sqlite3.connect(":memory:")
    try:
        sql = migration.read_text()
        database.executescript(sql)
        database.execute("INSERT INTO products VALUES (?, ?)", ("item-1", "First"))
        database.executescript(sql)
        assert database.execute("SELECT name FROM products WHERE id = 'item-1'").fetchone() == ("First",)
        for values in ((None, "missing"), ("item-1", "duplicate"), ("item-2", None)):
            try:
                database.execute("INSERT INTO products VALUES (?, ?)", values)
            except sqlite3.IntegrityError:
                continue
            raise AssertionError(f"Migration allowed invalid record {values}")
    finally:
        database.close()


def check_presets_and_json(parent):
    version = run(["--version"], parent)
    assert "KoTandem CLI" in version.stdout

    dry_target = parent / "dry-mobile"
    dry = run(
        ["init", str(dry_target), "--package", "dev.example.mobile", "--preset", "kmp-mobile", "--dry-run", "--json"],
        parent,
        env=clean_env(KOTANDEM_HOME=str(ROOT)),
    )
    dry_payload = json.loads(dry.stdout)
    assert dry_payload["format"] == "kotandem-init" and dry_payload["version"] == 1
    assert dry_payload["dryRun"] is True
    assert dry_payload["spec"]["client"] == "kmp-shared"
    assert dry_payload["spec"]["database"] == "sqlite"
    assert dry_payload["spec"]["offline"] is True
    assert "client/build.gradle.kts" in dry_payload["files"]
    assert not dry_target.exists()

    mobile = parent / "mobile-app"
    created = run(
        ["init", str(mobile), "--package", "dev.example.mobile", "--preset", "kmp-mobile", "--json"],
        parent,
        env=clean_env(KOTANDEM_HOME=str(ROOT)),
    )
    created_payload = json.loads(created.stdout)
    assert created_payload["dryRun"] is False
    assert (mobile / "kotandem.yaml").is_file()
    assert (mobile / "client/build.gradle.kts").is_file()
    assert (mobile / "mobile/src/commonMain/kotlin/dev/example/mobile/mobile/ui/GreetingApp.kt").is_file()
    assert (mobile / "android/src/main/AndroidManifest.xml").is_file()
    assert (mobile / "ios/MobileApp.xcodeproj/project.pbxproj").is_file()
    assert (mobile / "server/sql/001_init.sql").is_file()
    assert not (mobile / "config/client.yaml").exists()

    http_feature = run(["generate", "feature", "order", "--http"], mobile)
    assert "Created:" in http_feature.stdout
    order_api = (mobile / "contract/src/commonMain/kotlin/dev/example/mobile/contract/api/OrderApi.kt").read_text()
    assert '@Group("/orders")' in order_api and '@Get("/{id}")' in order_api
    assert 'findProject(":server")' in (mobile / "build.gradle.kts").read_text()

    run(["generate", "repository", "Order"], mobile)
    run(["migration", "create", "add_order_note"], mobile)
    assert (mobile / "server/sql/002_add_order_note.sql").is_file()
    check_full_feature(mobile)

    doctor_json = json.loads(
        run(["doctor", "--database", "--json"], mobile, env=clean_env(KOTANDEM_TOKEN="secret-token-value-0123456789")).stdout
    )
    assert doctor_json["format"] == "kotandem-doctor" and doctor_json["version"] == 1
    assert doctor_json["ok"] is True
    assert doctor_json["summary"]["failed"] == 0

    maven_dir = parent / "maven-app"
    run(
        [
            "init", str(maven_dir), "--package", "dev.example.cloud",
            "--preset", "backend", "--db", "postgres",
            "--sdk-mode", "maven", "--sdk-version", "0.2.0",
            "--maven-repo", "https://maven.example.dev/releases",
        ],
        parent,
        env=clean_env(KOTANDEM_HOME=str(ROOT)),
    )
    assert not (maven_dir / ".kotandem-home").exists()
    assert "kotandem-bom" in (maven_dir / "server/build.gradle.kts").read_text()
    maven_doctor = json.loads(run(["doctor", "--json"], maven_dir).stdout)
    assert maven_doctor["ok"] is True

    central = parent / "published-app"
    sdk_env = clean_env(KOTANDEM_HOME=str(ROOT))
    run(["init", str(central), "--preset", "fullstack", "--sdk-mode", "maven"], parent, env=sdk_env)
    report = json.loads(run(["doctor", "--json"], central, env=sdk_env).stdout)
    assert report["ok"] is True
    assert not any("local plugin fallback" in check["detail"] for check in report["checks"])

    run(["init", str(parent / "bad-offline"), "--offline"], parent, expected=2, env=clean_env(KOTANDEM_HOME=str(ROOT)))
    run(["init", str(parent / "bad-repo"), "--maven-repo", "https://example.com"], parent, expected=2, env=clean_env(KOTANDEM_HOME=str(ROOT)))
    return mobile


def check_gradle(project):
    target = host_target()
    command = [
        str(project / "gradlew"), "--console=plain", "-PkoTarget=" + target,
        "generateUserApi", "generateServerAssembly", "generateServerRepositories", "generateServerMigrations",
        "checkStandards", "compileKotlin" + target[0].upper() + target[1:],
    ]
    result = subprocess.run(command, cwd=project, env=clean_env(), capture_output=True, text=True, timeout=900)
    if result.returncode:
        raise AssertionError(result.stdout + result.stderr)
    run(["dev", "--once", "--target", target, "--task", "help"], project, timeout=900)


def check_mobile_gradle(project):
    target = host_target()
    suffix = target[0].upper() + target[1:]
    env = clean_env()
    xcode = Path("/Applications/Xcode.app/Contents/Developer")
    if target == "macosArm64" and "DEVELOPER_DIR" not in env and xcode.is_dir():
        env["DEVELOPER_DIR"] = str(xcode)

    def gradle(*args):
        command = [str(project / "gradlew"), "--console=plain", *args]
        result = subprocess.run(command, cwd=project, env=env, capture_output=True, text=True, timeout=900)
        if result.returncode:
            raise AssertionError(result.stdout + result.stderr)

    gradle(
        "-PkoTarget=" + target, "checkStandards", "checkContractCompatibility",
        ":server:linkDebugExecutable" + suffix, ":client:compileKotlin" + suffix,
    )
    gradle("-PkoTarget=jvm", "checkStandards", ":client:jvmTest", ":server:jvmTest")
    if env.get("ANDROID_HOME") or env.get("ANDROID_SDK_ROOT"):
        # Match an IDE import without any KoTandem-specific Gradle flags.
        gradle(":android:assembleDebug", ":mobile:testAndroidHostTest")
        assert (project / "android/build/outputs/apk/debug/android-debug.apk").is_file()
    if target == "macosArm64":
        gradle(
            "-PkoTarget=iosSimulatorArm64", ":client:compileTestKotlinIosSimulatorArm64",
            ":mobile:compileKotlinIosSimulatorArm64", ":mobile:compileTestKotlinIosSimulatorArm64",
        )


def host_target():
    system = os.uname()
    if system.sysname == "Darwin" and system.machine == "arm64":
        return "macosArm64"
    if system.sysname == "Linux" and system.machine in {"x86_64", "amd64"}:
        return "linuxX64"
    if system.sysname == "Linux" and system.machine in {"aarch64", "arm64"}:
        return "linuxArm64"
    raise RuntimeError("Add a host target for this platform before running --gradle")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--gradle", action="store_true", help="also run Gradle generation, standards and dev --once")
    parser.add_argument("--no-build", action="store_true", help="skip ./gradlew -p kotandem-cli installDist")
    args = parser.parse_args()
    if not args.no_build:
        build = subprocess.run(
            [str(ROOT / "gradlew"), "-p", str(ROOT / "kotandem-cli"), "--console=plain", "installDist"],
            cwd=ROOT, env=clean_env(), capture_output=True, text=True, timeout=300,
        )
        if build.returncode:
            raise AssertionError(build.stdout + build.stderr)
    assert CLI.is_file(), f"Missing {CLI}; run ./gradlew -p kotandem-cli installDist"
    with tempfile.TemporaryDirectory(prefix="kotandem-cli-") as temp:
        parent = Path(temp)
        help_result = run(["--help"], parent)
        assert "generate feature" in help_result.stdout and "migration create" in help_result.stdout
        run(["generate", "feature", "../bad"], parent, expected=2)
        check_dev_usage()
        invalid = run(
            ["init", "invalid", "--package", "bad/../path"], parent, expected=2,
            env=clean_env(KOTANDEM_HOME=str(ROOT)),
        )
        assert "Invalid Kotlin package" in invalid.stderr and not (parent / "invalid").exists()
        project = init_project(parent)
        before = (project / "build.gradle.kts").read_bytes()
        run(["init", "demo", "--package", PACKAGE], parent, expected=2, env=clean_env(KOTANDEM_HOME=str(ROOT)))
        assert (project / "build.gradle.kts").read_bytes() == before
        check_feature(project)
        check_repository(project, parent)
        check_migration(project)
        check_migration_tools(project, parent)
        check_symlink_escape(parent)
        check_doctor(project, parent)
        check_inspect(project, parent)
        check_openapi(project, parent)
        check_sdk(project, parent)
        check_database_preflight(parent)
        check_soak_help()
        mobile_project = check_presets_and_json(parent)
        if args.gradle:
            fresh = init_project(parent, "gradle-check")
            run(["generate", "feature", "user"], fresh)
            run(["generate", "repository", "User"], fresh)
            run(["migration", "create", "add_user_email"], fresh)
            check_gradle(fresh)
            check_mobile_gradle(mobile_project)
        print("KoTandem CLI black-box checks passed")


if __name__ == "__main__":
    main()
