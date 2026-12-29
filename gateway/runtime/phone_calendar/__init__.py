"""Local Android calendar tool registered through the standard Hermes plugin API.

Uses upstream v1.1.2 ``ctx.request_client`` (``plugin.request``) bound per
profile via closure so calendar-only users never trigger ``UserDeviceDescriptor``
or unsolicited ``DEVICE_TOOL_NAMES`` file tools. Reads call IDs strictly from
``approval.context.current_tool_call_id()``.
"""
from . import events

CHANNEL = events.CHANNEL
PLUGIN_ID = events.PLUGIN_ID
CLIENT_REQUEST_NAME = events.CLIENT_REQUEST_NAME
RPC_METHOD = events.RPC_METHOD
SCHEMA = events.SCHEMA
handle = events.handle


def register(ctx):
    request_client = getattr(ctx, "request_client", None)

    def _handler(args, **kwargs):
        return events.handle_with_client(args, request_client, **kwargs)

    ctx.register_tool(
        name="phone_calendar",
        toolset="phone_calendar",
        schema=SCHEMA,
        handler=_handler,
    )
