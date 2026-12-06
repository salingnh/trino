"""Generate the OpenAPI response schema used by the connector."""
import json
from pathlib import Path


def build():
    fields = {name: {"type": "string"} for name in ("actor_id", "actor_username", "url", "domain", "type", "platform", "platform_alias")}
    fields = {"source_type": {"type": "integer", "format": "int64"}, **fields, "is_social": {"type": "boolean"}}
    response = {"type": "object", "required": ["statusCode", "message", "result"], "properties": {
        "statusCode": {"type": "integer"}, "message": {"type": "string"},
        "result": {"type": "array", "items": {"$ref": "#/components/schemas/Source"}}}}
    request = {"type": "object", "required": ["sources"], "properties": {
        "parse_only": {"type": "boolean", "default": False},
        "parse_display_name": {"type": "boolean", "default": False},
        "sources": {"type": "array", "minItems": 1, "items": {"type": "string"}}}}
    return {"openapi": "3.0.3", "info": {"title": "Read-only enrich mock", "version": "1.0.0",
            "description": "One million synthetic profiles on disk. No Facebook requests, no list endpoint."},
        "paths": {"/api/scrap-command/v1/Scrap/ExtractSource": {"post": {
            "operationId": "extractSources", "summary": "Enrich explicitly supplied source URLs",
            "requestBody": {"required": True, "content": {"application/json": {"schema": request}}},
            "responses": {"200": {"description": "Read-only lookup result", "content": {"application/json": {"schema": response}}}}}}},
        "components": {"schemas": {"Source": {"type": "object", "required": list(fields), "properties": fields}}}}


if __name__ == "__main__":
    Path(__file__).with_name("openapi.json").write_text(json.dumps(build(), ensure_ascii=False, indent=2) + "\n")
