"""Generate the bundled OpenAPI document served to humans and loaded by Trino."""
import json
from pathlib import Path


def build():
    integer = {"type": "integer", "format": "int64"}
    schemas = {
        "Customer": {"type": "object", "required": ["id", "name", "active", "birth_date", "address", "tags"], "properties": {
            "id": integer, "name": {"type": "string"}, "active": {"type": "boolean"},
            "birth_date": {"type": "string", "format": "date"},
            "address": {"type": "object", "required": ["city", "country"], "properties": {
                "city": {"type": "string"}, "country": {"type": "string"}}},
            "tags": {"type": "array", "items": {"type": "string"}}}},
        "Order": {"type": "object", "required": ["id", "customer_id", "total", "status", "ordered_at"], "properties": {
            "id": integer, "customer_id": integer, "total": {"type": "number", "format": "double"},
            "status": {"type": "string"}, "ordered_at": {"type": "string", "format": "date-time"}}},
        "ServiceInfo": {"type": "object", "required": ["name", "version", "read_only"], "properties": {
            "name": {"type": "string"}, "version": {"type": "string"}, "read_only": {"type": "boolean"}}},
        "Error": {"type": "object", "required": ["error"], "properties": {"error": {"type": "string"}}},
    }

    def response(schema, description="Successful response"):
        return {"description": description, "content": {"application/json": {"schema": schema}}}

    paths = {}
    for resource, model, operation, filters in (
        ("customers", "Customer", "listCustomers", ["id"]),
        ("orders", "Order", "listOrders", ["id", "customer_id"]),
    ):
        page_schema = {"type": "object", "required": ["data", "pages", "items", "page", "page_size"], "properties": {
            "data": {"type": "array", "items": {"$ref": f"#/components/schemas/{model}"}},
            "pages": {"type": "integer", "minimum": 1}, "items": {"type": "integer", "minimum": 0},
            "page": {"type": "integer", "minimum": 1}, "page_size": {"type": "integer", "minimum": 1}}}
        parameters = [
            {"name": "page", "in": "query", "description": "Page number, starting at 1", "schema": {"type": "integer", "minimum": 1, "default": 1}},
            {"name": "page_size", "in": "query", "description": "Rows per page", "schema": {"type": "integer", "minimum": 1, "maximum": 100, "default": 2}},
        ] + [{"name": field, "in": "query", "description": "Exact equality filter", "schema": integer} for field in filters]
        paths["/" + resource] = {"get": {"operationId": operation, "summary": "List " + resource,
            "parameters": parameters, "responses": {"200": response(page_schema),
                "400": response({"$ref": "#/components/schemas/Error"}, "Invalid query parameters")}}}
    paths["/info"] = {"get": {"operationId": "getServiceInfo", "summary": "Read one service info object",
        "responses": {"200": response({"$ref": "#/components/schemas/ServiceInfo"})}}}
    search_schema = {"type": "object", "properties": {
        "tenant": {"type": "string"},
        "filters": {"type": "object", "properties": {"groups": {"type": "array", "minItems": 1, "maxItems": 1,
            "items": {"type": "object", "properties": {"ids": {"type": "array", "items": integer},
                "active": {"type": "boolean", "nullable": True}}}}}},
        "page": {"type": "integer", "minimum": 1, "default": 1},
        "page_size": {"type": "integer", "minimum": 1, "maximum": 100, "default": 2}}}
    paths["/customers/search"] = {"post": {"operationId": "searchCustomers", "summary": "Read-only customer search with nested arrays",
        "requestBody": {"required": True, "content": {"application/json": {"schema": search_schema}}},
        "responses": paths["/customers"]["get"]["responses"]}}
    return {"openapi": "3.0.3", "info": {"title": "Trino schema inference demo", "version": "1.0.0",
            "description": "Read-only customers/orders mock. Schema inference demo; pagination remains explicit in connector YAML."},
        "servers": [{"url": "http://172.16.11.138:13001"}], "paths": paths, "components": {"schemas": schemas}}


if __name__ == "__main__":
    Path(__file__).with_name("openapi.json").write_text(json.dumps(build(), ensure_ascii=False, indent=2) + "\n")
