#!/usr/bin/env python3
"""Build a compact, authenticated Google Drive metadata inventory for Segovia TV."""
import json
import os
import sys
from datetime import datetime, timezone
from pathlib import Path

import google.auth.transport.requests
from google.oauth2 import service_account
import requests

SCOPES = ["https://www.googleapis.com/auth/drive.readonly"]
DRIVE_API = "https://www.googleapis.com/drive/v3"
FOLDERS = {
    "banners": ("1Jmiy0pS0KFTimmJHSUKWNRnG6z8fYKRw", "1UX741Rrn4DHvfprYNWa4bAsTeXrVR_sk"),
    "posters": ("1DERKj60FecuHH7olLPhCd05hA8UuRYNX", "14a_v8BIgPqDZ_ECDGsemWdot-1xrBLBG"),
    "season_posters": ("16xWepJI0aA0AhyumL4-11rHXf2CPqZNW", "11KYkyl_cT9NEMildV1eMRfebj9BauKDs"),
    "synopses": ("1u7KhNp1wLtXlnw3wEbMRIM3S4TYDKDxN", "1ZAKUVh4QjNmOwhzNOO6hZ4N0hyjwFX-q"),
    "season_synopses": ("11DWfVFAVZZEcVKXJnIpjkX88ajDcJ47R", "1wV6sr7qAbopek1x3N4aIYBSzMkSfnXc-"),
}
FIELDS = "nextPageToken,files(id,name,mimeType,modifiedTime,size,md5Checksum,webViewLink,parents)"

def authorized_session(secret_json):
    info = json.loads(secret_json)
    credentials = service_account.Credentials.from_service_account_info(info, scopes=SCOPES)
    credentials.refresh(google.auth.transport.requests.Request())
    session = requests.Session()
    session.headers.update({"Authorization": f"Bearer {credentials.token}"})
    return session

def list_children(session, folder_id):
    result, page = [], None
    while True:
        params = {
            "q": f"'{folder_id}' in parents and trashed = false",
            "pageSize": 1000,
            "fields": FIELDS,
            "supportsAllDrives": "true",
            "includeItemsFromAllDrives": "true",
        }
        if page:
            params["pageToken"] = page
        response = session.get(f"{DRIVE_API}/files", params=params, timeout=60)
        response.raise_for_status()
        payload = response.json()
        result.extend(payload.get("files", []))
        page = payload.get("nextPageToken")
        if not page:
            return result

def list_recursive(session, root_id):
    output, pending, visited = [], [root_id], set()
    while pending:
        folder_id = pending.pop()
        if folder_id in visited:
            continue
        visited.add(folder_id)
        for item in list_children(session, folder_id):
            if item.get("mimeType") == "application/vnd.google-apps.folder":
                pending.append(item["id"])
            else:
                output.append(item)
    return output

def main():
    primary = os.environ.get("GOOGLE_SERVICE_ACCOUNT_PRIMARY", "").strip()
    backup = os.environ.get("GOOGLE_SERVICE_ACCOUNT_BACKUP", "").strip()
    if not primary or not backup:
        raise RuntimeError("Both Google service-account secrets must be configured.")
    sessions = {
        "principal": authorized_session(primary),
        "secundaria": authorized_session(backup),
    }
    inventory = {}
    errors = {}
    for category, (primary_id, backup_id) in FOLDERS.items():
        # Las dos cuentas pueden contener archivos distintos. No usar la secundaria
        # solamente como fallback: eso descartaba todo su catálogo cuando la carpeta
        # principal tenía aunque fuera un único archivo.
        chosen = []
        seen_names = set()
        attempts = [
            ("principal", primary_id),
            ("secundaria", backup_id),
        ]
        for account, folder_id in attempts:
            try:
                items = list_recursive(sessions[account], folder_id)
                added = 0
                for item in items:
                    name = item.get("name", "").strip()
                    if not name:
                        continue
                    dedupe_key = name.casefold()
                    if dedupe_key in seen_names:
                        continue
                    seen_names.add(dedupe_key)
                    chosen.append((account, item))
                    added += 1
                print(f"{category}/{account}: {len(items)} encontrados, {added} incorporados")
            except Exception as exc:
                errors[f"{category}_{account}"] = str(exc)[:500]
                print(f"WARNING {category}/{account}: {exc}", file=sys.stderr)
        inventory[category] = [
            {
                "id": item["id"],
                "name": item.get("name", ""),
                "mimeType": item.get("mimeType", ""),
                "modifiedTime": item.get("modifiedTime"),
                "size": item.get("size"),
                "md5Checksum": item.get("md5Checksum"),
                "webViewLink": item.get("webViewLink"),
                "downloadUrl": f"{DRIVE_API}/files/{item['id']}?alt=media",
                "account": account,
            }
            for account, item in chosen
        ]
        print(f"{category}: {len(chosen)} archivos combinados de ambas cuentas")
    total = sum(len(items) for items in inventory.values())
    if total == 0:
        raise RuntimeError("Drive inventory is empty; refusing to replace the last valid JSON.")
    manifest = {
        "schemaVersion": 1,
        "generatedAt": datetime.now(timezone.utc).isoformat(),
        "refreshHours": 6,
        "totalFiles": total,
        "categories": inventory,
        "warnings": errors,
    }
    target = Path("metadata/metadata.json")
    target.parent.mkdir(parents=True, exist_ok=True)
    temp = target.with_suffix(".json.tmp")
    temp.write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    temp.replace(target)
    print(f"Manifest written: {target} ({total} files)")

if __name__ == "__main__":
    try:
        main()
    except Exception as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        raise
