---
name: cli-context-update
description: Verify local CLI context rules and rebuild eligible historical views.
---

Use creator_cli_context with action status to check the observed client version and the last result. Only use refresh for an explicit maintenance request. It runs synthetic checks locally. On success the journal can derive additional views for retained records without replaying messages or tools. A negative result means maintenance failed. Zero means no new views were created.

The verified AGY 1.5.31 profile is limited to a managed agent with one lazy MCP server and no native tools. Do not infer generation settings from another connection. Unknown versions and mismatched profiles remain partial. Do not change CLI endpoints, read authentication data, route signed-in traffic through a proxy, run a workspace script or treat a user-installed skill as a rule package.
