"""Local Android calendar tool registered through the standard Hermes plugin API.

This plugin routes requests exclusively through the embedded gateway's live,
revocable task-bound device route (``route_for_task(kwargs.get("task_id"))`` on
``LOCAL_CALENDAR_BRIDGE``). It is not exposed through ``CONNECTOR_V2`` and has
no standalone port or process-level bearer bypass.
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
