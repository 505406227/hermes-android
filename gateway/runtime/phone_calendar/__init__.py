"""Local Android calendar tool registered through the standard Hermes plugin API.

Routes calls through ``route_for_task(kwargs.get("task_id"))`` and reads the
active call ID strictly from ``approval.context.current_tool_call_id()``.
"""
from . import events

CHANNEL = events.CHANNEL
RPC_METHOD = events.RPC_METHOD
SCHEMA = events.SCHEMA
handle = events.handle


def register(ctx):
    ctx.register_tool(
        name="phone_calendar",
        toolset="phone_calendar",
        schema=SCHEMA,
        handler=handle,
    )
