"""Local Android calendar tool registered through the standard Hermes plugin API.

This plugin communicates strictly over the app-local loopback bridge
(``LOCAL_CALENDAR_BRIDGE``). It is not exposed through ``CONNECTOR_V2``.
"""
from . import events

CHANNEL = events.CHANNEL
SCHEMA = events.SCHEMA
handle = events.handle


def register(ctx):
    ctx.register_tool(
        name="phone_calendar",
        toolset="phone_calendar",
        schema=SCHEMA,
        handler=handle,
    )
