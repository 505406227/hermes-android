"""Bind literal, computed, forwarded and reverse Hermes gateway operations separately."""

from __future__ import annotations

from pathlib import Path
import re

from service_http import literal, values
from service_index import HERMES, PHONE, RUNTIME

METHOD = re.compile(r"[a-z][a-z0-9_]+(?:\.[a-zA-Z_0-9-]+){1,5}")
READS = set("""
usage.bars billing.state subscription.state subscription.preview billing.charge_status free_tier.status
profiles.list model.options profiles.describe profiles.get_asset config.get display.status display.thumbnail
connectors.list connectors.catalog connectors.accounts connectors.tools connectors.operation.status
connectors.policy.get prompt.history.list runtime.describe session.control.read groups.state groups.log
groups.list groups.capabilities groups.attachment.download approval.pending prompt.receipt session.events.since
session.active_list subagent.list session.info inbox.list session.context_breakdown session.stats
handoff.state subagent.tail session.foreign.list session.foreign.preview session.worktrees subagent.roster
bot_delivery.list process.list vault.list vault.sources rollback.list rollback.diff projects.project_sessions
projects.list projects.tree projects.for_cwd onboarding.state session.list
""".split())

FORWARDERS = {
    "call": 0, "callProfile": 1, "callGroup": 0, "callParityTool": 1, "respondToPrompt": 0,
    "peerCall": 0, "hostCall": 0, "rpc": 0, "ProjectChange": 0, "StopRpcStep": 0,
}
EXTRA = {
    ("NativeGatewaySocket", "request"): 1, ("FirstTurnModel", "read"): 0,
    ("HostedGroups", "read"): 0, ("HostedGroupProtocol", "query"): 0, ("RelayGroupLookup", "lookup"): 0,
    ("CommandCenterModels", "rpc"): 2, ("NativeGatewayConnection", "call"): 1,
    ("SubagentRosterViews", "call"): 1,
    ("BotProfileClient", "call"): 1, ("CapabilityManagementClient", "call"): 1,
}
# These are filtered through authorization and state checks before dispatch.
OPTION_BINDINGS = {
    "HostedGroupRoom": {"groups.approve", "groups.retry", "groups.discard"},
    "ServerQueue": {"prompt.cancel", "prompt.resume_queue", "prompt.resolve_unknown",
                    "prompt.steer_queued", "prompt.replace_queued"},
    "SelectedSideFiles": {"prompt.background", "prompt.btw", "slash.exec"},
}
ACTIVE_BINDINGS = {
    ("NativeAttachmentUpload", "rpc"): ("image.attach_bytes", "media.attach_bytes", "pdf.attach", "file.attach"),
    ("SideAttachmentUpload", "rpc"): ("media.attach_bytes", "file.attach"),
    ("SideAttachmentDelivery", "call"): ("prompt.background", "prompt.btw"),
}
PHONE_OPS = re.compile(r"(calendar|reminders|alarms|timers|contacts|health|location)\.\w+")
# These calls use shared WS channels. A send's return value only confirms queuing.
FRAME_FILES = {
    "LiveVoiceClient": "voice", "NativeVoiceSocket": "audio", "NativeVoiceStreams": "audio",
    "BotScreenClient": "display", "TerminalClient": "terminal", "NativeGatewaySocket": "rpc",
}
REVERSE = {"event", "approval", "clarify", "device.authorize", "device.cancel", "device.exec", "device.release"}


def strings(graph):
    """Yield actual Kotlin string expressions, never KDoc or comments."""
    for row in graph.src.rows():
        if row[0] == "Q":
            value = literal(graph.src.span(row[1], row[2]))
            if value:
                yield row[1], value


def nearest(graph, offset):
    # Used only for non-call literals such as when branches and computed getters.
    symbol = None
    for c in graph.calls:
        if c.owner and c.owner.row[1] <= offset < c.owner.row[2]:
            if not symbol or c.owner.row[1] > symbol.row[1]:
                symbol = c.owner
    return symbol


def point(service, graph, offset, target, *args, **opts):
    symbol = nearest(graph, offset)
    return service.add(graph.src.path, graph.src.at(offset), symbol.owner if symbol else Path(graph.src.path).stem,
                       target, *args, declaration=symbol.id if symbol else "", **opts)


def rpc(service, c, method, **opts):
    prefix = method.split(".")[0]
    read = method in READS
    policy, effect = ("read", "read") if read else ("mutation", "change")
    if prefix in {"billing", "subscription", "free_tier", "vault"} or method in {
            "approval.respond", "clarify.respond", "display.install", "display.observe", "connection.respond",
            "diagnostics.share_nous", "groups.approve", "groups.attachment.upload"}:
        policy, effect = "private", "sensitive-read" if read else "sensitive-change"
    elif method in {"connectors.connect", "groups.peer.register", "groups.peer.invite"}:
        policy, effect = "oauth", "pair"
    elif method in {"display.thumbnail", "profiles.get_asset", "groups.attachment.download"}:
        policy = "media"
    elif method in {"client.activity", "client.hello", "client.capabilities"}:
        policy, effect = "stream", "session-state"
    elif method in {"prompt.submit", "prompt.btw", "prompt.background", "command.dispatch",
                    "slash.exec", "groups.send", "groups.continue", "groups.retry", "prompt.resume_queue"}:
        effect = "submit"
    args = dict(transport="json-rpc/ws", requirement="conditional", downstream=HERMES,
                policy=policy, effect=effect, evidence="bound-rpc", via="NativeGatewaySocket.request")
    args.update(opts)
    service.call(c, "hermes.rpc." + prefix, method, method, **args)


def bind_calls(service, graph, file):
    for c in graph.calls:
        if c.kind != "C" or not c.owner:
            continue
        if file in FRAME_FILES and c.name == "send":
            area = FRAME_FILES[file]
            if file == "LiveVoiceClient":
                area = "audio" if "NativeSocket" in c.signature or "DirectOrigin" in c.signature else "voice"
            service.call(c, "hermes.ws." + area if area != "voice" else "voice.direct",
                         c.owner.name, "{active " + area + " socket}", transport="ws(s)", kind="frame",
                         requirement="conditional", policy="stream", effect="send",
                         downstream=HERMES if area != "voice" else "lease-provider")
        if c.name in {"SlashCommandSpec", "UpstreamSlashCommandSpec"}:
            for arg, start, end in c.params():
                if arg == "rpcMethod" and (method := literal(c.src.span(start, end))):
                    rpc(service, c, method, kind="declaration", evidence="slash-metadata", via=c.name)
            continue
        if c.name == "put" and file in {"SystemOpsClient", "NativeGatewaySocket"}:
            args = values(c)
            if len(args) == 2 and literal(args[0]) == "method":
                method = literal(args[1])
                if method == "diagnostics.share_nous":
                    rpc(service, c, method, kind="declaration", evidence="builder-no-production-caller", via=c.owner.name)
                elif method == "client.activity":
                    rpc(service, c, method, via="sendActivity")
            continue
        key = file, c.name
        pos = EXTRA.get(key, FORWARDERS.get(c.name))
        if pos is None or file in {"PushRelayProtocol", "GatewayCapabilityCache", "HermesNativeAuth"}:
            continue
        args = values(c)
        if not args:
            continue
        if file == "PhoneGateway" and c.name == "call":
            for op in re.findall(r"PhoneProtocol\.(\w+)", args[0]):
                remote = op in {"MODELS", "ACCOUNT_START", "ACCOUNT_FINISH"}
                private = op.startswith("ACCOUNT_") or op in {"HTTP", "SOCKET"}
                service.call(c, "runtime.binder", op, "PhoneProtocol." + op, kind="ipc", downstream=RUNTIME,
                             transport="binder", policy="oauth" if private and remote else "runtime" if remote else "local",
                             effect="invoke", requirement="conditional" if remote else "none",
                             via="GatewayService.onTransact")
            continue
        literals = [literal(a) for a in args]
        if c.name in {"ProjectChange", "StopRpcStep"}:
            pos = next((i for i, s in enumerate(literals) if METHOD.fullmatch(s)), pos)
        if pos >= len(args):
            continue
        method = literals[pos]
        if METHOD.fullmatch(method):
            declaration = c.name in {"ProjectChange", "StopRpcStep"}
            rpc(service, c, method, kind="binding" if declaration else "operation",
                evidence="dispatch-input" if declaration else "bound-rpc")
        elif key in ACTIVE_BINDINGS:
            for option in ACTIVE_BINDINGS[key]:
                rpc(service, c, option, condition=args[pos], evidence="computed-rpc")
        elif file == "NativeGatewayConnection" and args[pos] == "selection.destination.method":
            for option in ("prompt.btw", "prompt.background", "slash.exec"):
                rpc(service, c, option, condition=args[pos], evidence="computed-rpc")
        elif method:
            service.unresolved(c.src.path, c.line, c.name, "unbound literal RPC")
        elif c.name in {"ProjectChange", "StopRpcStep"}:
            service.unresolved(c.src.path, c.line, c.name, "new computed operation")
        elif not (file == "HostedGroups" and c.name == "read" and c.receiver):
            service.call(c, "hermes.rpc", "dispatch", "{" + args[pos] + "}", kind="transport",
                         transport="json-rpc/ws", requirement="conditional", downstream=HERMES,
                         effect="dispatch", policy="unknown", evidence="forwarded-method")


EVENT_TYPES = set("""
gateway.ready request.cancel groups.changed message.reaction background.complete btw.complete
message.start message.delta message.interim message.complete message.error reasoning.delta agent.step
tool.start tool.complete tool.progress tool.generating subagent.start subagent.complete subagent.spawn_requested
subagent.thinking subagent.progress subagent.tool approval.request approval.settled clarify.request clarify.settled
moa.aggregating moa.reference moa.phase moa.progress session.replay_gap
""".split())


def bind_protocol(service, graph, file):
    if file not in OPTION_BINDINGS and file not in {
        "NativeGatewaySocket", "NativeTurn", "NativePrompts", "NativeSubagents", "ServerRequestHandlers",
        "Events", "NativeProfileRoutes", "MobileActionFlow", "MobileConnectorBackgroundService", "PhoneBridge",
    }:
        return
    for offset, method in strings(graph):
        if method in OPTION_BINDINGS.get(file, ()):
            point(service, graph, offset, "method", "hermes.rpc." + method.partition(".")[0],
                  method, method, kind="binding", transport="json-rpc/ws", downstream=HERMES,
                  policy="mutation", requirement="conditional", effect="change", evidence="dispatch-input")
        if file == "NativeProfileRoutes" and METHOD.fullmatch(method) and method != "approvals.mode":
            point(service, graph, offset, "authorization", "hermes.rpc." + method.partition(".")[0],
                  method, method, kind="guard", transport="json-rpc/ws", downstream=HERMES,
                  policy="private", requirement="none", effect="guard", evidence="permission-rule-only")
        if file in {"MobileActionFlow", "MobileConnectorBackgroundService"} and PHONE_OPS.fullmatch(method):
            symbol = nearest(graph, offset)
            if not symbol or symbol.name not in {"parseScopedAction", "action", "connectorOperationCapability"}:
                continue
            write = method.split(".")[1] in {"log", "create", "update", "delete", "start", "cancel", "complete"}
            point(service, graph, offset, "operation", "android.connector." + method.partition(".")[0],
                  method, method, kind="device", transport="android", requirement="none",
                  via="MobileRequestProcessor", policy="private", effect="device-write" if write else "device-read",
                  evidence="permission-and-device-state-gated",
                  condition="Device execution only. Server claim and submission are separate.")
        if file in {"NativeGatewaySocket", "NativePrompts", "NativeSubagents", "Events", "NativeTurn"}:
            if method in EVENT_TYPES:
                point(service, graph, offset, "event", "hermes.ws.events", method, method, kind="event",
                      transport="json-rpc/ws", executor=HERMES, downstream=PHONE, policy="stream",
                      effect="receive", requirement="conditional", evidence="event-parser")
        if file in {"NativeGatewaySocket", "ServerRequestHandlers", "PhoneBridge"}:
            symbol = nearest(graph, offset)
            if not symbol:
                continue
            incoming = (file == "ServerRequestHandlers" and symbol.name == "INTERACTIVE_SERVER_REQUEST_METHODS")
            incoming |= file == "NativeGatewaySocket" and symbol.name == "onMessage" and method in REVERSE
            incoming |= file == "PhoneBridge" and method in REVERSE and method.startswith("device.")
            if incoming:
                point(service, graph, offset, "reverse", "hermes.ws.reverse", method, method,
                      kind="reverse", transport="json-rpc/ws", executor=HERMES, downstream=PHONE,
                      policy="private" if method != "event" else "stream", effect="receive",
                      requirement="conditional", evidence="server-request")


def scan_rpc(service, graph):
    file = Path(graph.src.path).stem
    bind_calls(service, graph, file)
    bind_protocol(service, graph, file)
