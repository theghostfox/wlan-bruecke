"""Das Fenster der WLAN-Brücke.

Es läuft im Hauptthread; alles andere (Server, Tray, Ordnerüberwachung) läuft daneben.
Tk verträgt keine Aufrufe aus fremden Threads. Diese legen deshalb Aufträge in eine
Warteschlange oder setzen bridge.ui_changed, und _poll() holt sie hier ab.
"""

from __future__ import annotations

from datetime import datetime
from pathlib import Path
import queue
import threading
import time
from tkinter import filedialog
from typing import Any, Callable

import customtkinter as ctk
import pyperclip
import qrcode
from tkinterdnd2 import DND_FILES, TkinterDnD

import windows_integration as winint

POLL_MS = 150
REFRESH_SECONDS = 0.5  # während einer großen Sicherung ändert sich ständig etwas
MAX_ROWS = 40

ACCENT = "#2563EB"
ACCENT_HOVER = "#1D4ED8"
CARD = ("#FFFFFF", "#1F2430")
PAGE = ("#F1F4F9", "#14171F")
SIDEBAR = ("#E4E9F2", "#1A1E28")
DROP = ("#E6EEFF", "#1B2540")
MUTED = ("#5B6577", "#98A2B3")
SUBTLE = ("#E4E9F2", "#2C3344")
SUBTLE_HOVER = ("#D3DBE9", "#394257")
TEXT = ("#111827", "#F3F4F6")
OK_COLOR, OFF_COLOR, ERROR_COLOR = "#16A34A", "#94A3B8", "#DC2626"

PAGES = ("Übersicht", "Koppeln", "Einstellungen")


def format_size(size: float) -> str:
    for unit in ("B", "KB", "MB"):
        if size < 1024:
            return f"{size:.0f} {unit}" if unit == "B" else f"{size:.1f} {unit}".replace(".", ",")
        size /= 1024
    return f"{size:.1f} GB".replace(".", ",")


def format_time(timestamp: float) -> str:
    moment = datetime.fromtimestamp(timestamp)
    if moment.date() == datetime.now().date():
        return f"heute, {moment:%H:%M}"
    return f"{moment:%d.%m.%Y, %H:%M}"


def shorten(text: str, limit: int) -> str:
    """Kürzt in der Mitte, damit die Dateiendung sichtbar bleibt."""
    if len(text) <= limit:
        return text
    tail = limit // 3
    return f"{text[:limit - tail - 1]}…{text[-tail:]}"


def group_outbox(items: list[dict[str, Any]]) -> list[dict[str, Any]]:
    """Fasst alle Dateien eines Ordners zu einer Zeile zusammen."""
    rows: list[dict[str, Any]] = []
    folders: dict[str, dict[str, Any]] = {}
    for item in items:
        folder = item.get("folder", "").split("/")[0]
        if not folder:
            is_text = item["kind"] == "text"
            title = " ".join(item["text"].split()) if is_text else item["name"]
            detail = "Text" if is_text else format_size(item["size"])
            rows.append({"title": title, "detail": detail, "ids": [item["id"]]})
            continue
        if folder not in folders:
            folders[folder] = {"title": folder, "ids": [], "size": 0}
            rows.append(folders[folder])
        folders[folder]["ids"].append(item["id"])
        folders[folder]["size"] += item["size"]
    for row in folders.values():
        n = len(row["ids"])
        row["detail"] = f"Ordner, {n} {'Datei' if n == 1 else 'Dateien'}, {format_size(row['size'])}"
    return rows


def small_button(parent: Any, text: str, command: Callable, main: bool = False) -> ctk.CTkButton:
    return ctk.CTkButton(
        parent, text=text, command=command, height=34 if main else 28, width=60,
        corner_radius=8, font=ctk.CTkFont(size=13 if main else 12),
        fg_color=ACCENT if main else SUBTLE,
        hover_color=ACCENT_HOVER if main else SUBTLE_HOVER,
        text_color="#FFFFFF" if main else TEXT,
    )


Row = tuple[str, str, str, Callable[[], None]]  # Titel, Zusatz, Knopf, Aktion


class RowList(ctk.CTkScrollableFrame):
    """Liste, die vorhandene Zeilen weiterverwendet, damit sie beim Ändern nicht flackert."""

    def __init__(self, parent: Any, empty_text: str) -> None:
        super().__init__(
            parent, fg_color=CARD, corner_radius=12,
            scrollbar_button_color=SUBTLE, scrollbar_button_hover_color=SUBTLE_HOVER,
        )
        self._rows: list[tuple[Any, ctk.CTkLabel, ctk.CTkLabel, ctk.CTkButton]] = []
        self._empty = ctk.CTkLabel(
            self, text=empty_text, text_color=MUTED, justify="left", wraplength=260,
            font=ctk.CTkFont(size=13),
        )
        self._more = ctk.CTkLabel(self, text="", text_color=MUTED, font=ctk.CTkFont(size=12))

    def show(self, rows: list[Row]) -> None:
        self._empty.pack_forget()
        self._more.pack_forget()
        shown = rows[:MAX_ROWS]
        while len(self._rows) < len(shown):
            self._rows.append(self._new_row())
        for line, *_ in self._rows[len(shown):]:
            line.destroy()
        del self._rows[len(shown):]
        for (_, title, detail, button), (text, extra, action, command) in zip(self._rows, shown):
            title.configure(text=shorten(text, 28))
            detail.configure(text=extra)
            button.configure(text=action, command=command)
        if not rows:
            self._empty.pack(anchor="w", padx=8, pady=10)
        if len(rows) > MAX_ROWS:
            self._more.configure(text=f"… und {len(rows) - MAX_ROWS} weitere")
            self._more.pack(anchor="w", padx=8, pady=6)

    def _new_row(self) -> tuple[Any, ctk.CTkLabel, ctk.CTkLabel, ctk.CTkButton]:
        line = ctk.CTkFrame(self, fg_color="transparent")
        line.pack(fill="x", pady=3, padx=4)
        # Zuerst der Knopf: So verdrängt ihn auch ein langer Name nicht.
        button = small_button(line, "", lambda: None)
        button.pack(side="right", padx=(8, 0))
        texts = ctk.CTkFrame(line, fg_color="transparent")
        texts.pack(side="left", fill="x", expand=True)
        title = ctk.CTkLabel(
            texts, text="", anchor="w", height=18, font=ctk.CTkFont(size=13), text_color=TEXT
        )
        title.pack(fill="x")
        detail = ctk.CTkLabel(
            texts, text="", anchor="w", height=16, font=ctk.CTkFont(size=11), text_color=MUTED
        )
        detail.pack(fill="x")
        return line, title, detail, button


class MainWindow(ctk.CTk, TkinterDnD.DnDWrapper):
    """bridge ist das Modul wlan_bruecke; es stellt Daten und Aktionen bereit."""

    def __init__(self, bridge: Any) -> None:
        super().__init__(fg_color=PAGE)
        self.withdraw()
        self.bridge = bridge
        self._commands: queue.SimpleQueue[Callable[[], None]] = queue.SimpleQueue()
        self._shown_outbox: Any = None
        self._shown_history: Any = None
        self._shown_link = ""
        self._refreshed_at = 0.0

        self.title("WLAN-Brücke")
        self.geometry("940x640")
        self.minsize(820, 560)
        self.protocol("WM_DELETE_WINDOW", self._close)
        self._set_icon()

        self.grid_columnconfigure(1, weight=1)
        self.grid_rowconfigure(0, weight=1)
        self._build_sidebar()
        self.pages = {
            "Übersicht": self._build_overview(),
            "Koppeln": self._build_pairing(),
            "Einstellungen": self._build_settings(),
        }
        self.show_page("Übersicht")
        self._enable_drop()
        self.after(POLL_MS, self._poll)

    # --- Aufrufe aus anderen Threads ------------------------------------------

    def request_show(self, page: str = "") -> None:
        self._commands.put(lambda: self._show(page))

    def request_quit(self) -> None:
        self._commands.put(self.quit)

    # --- Grundgerüst ----------------------------------------------------------

    def _poll(self) -> None:
        # Zuerst neu planen: Ein Fehler darf die Schleife nicht dauerhaft anhalten.
        self.after(POLL_MS, self._poll)
        while not self._commands.empty():
            self._commands.get()()
        if (
            self.winfo_viewable()
            and self.bridge.ui_changed.is_set()
            and time.monotonic() - self._refreshed_at > REFRESH_SECONDS
        ):
            self.bridge.ui_changed.clear()
            self._refresh()

    def report_callback_exception(self, exc: Any, value: Any, traceback: Any) -> None:
        self.bridge.logger.error("Fehler im Fenster", exc_info=(exc, value, traceback))

    def _show(self, page: str) -> None:
        if page:
            self.show_page(page)
        self._refresh()
        self.deiconify()
        self.lift()
        # Kurz ganz nach vorn, sonst blinkt unter Windows nur das Taskleistensymbol.
        self.attributes("-topmost", True)
        self.after(300, lambda: self.attributes("-topmost", False))
        self.focus_force()

    def _close(self) -> None:
        self.withdraw()
        if not self.bridge.config.get("close_hint_shown", False):
            self.bridge.config.set("close_hint_shown", True)
            self.bridge.tray_notify(
                "WLAN-Brücke läuft weiter",
                "Das Fenster öffnet sich wieder über das blaue Symbol neben der Uhr.",
            )

    def _set_icon(self) -> None:
        if not winint.IS_WINDOWS:
            return
        icon = self.bridge.APP_DIR / "fenster.ico"
        self.bridge.create_tray_image().save(icon, sizes=[(16, 16), (32, 32), (48, 48), (64, 64)])
        self.iconbitmap(str(icon))

    def _build_sidebar(self) -> None:
        bar = ctk.CTkFrame(self, fg_color=SIDEBAR, corner_radius=0, width=200)
        bar.grid(row=0, column=0, sticky="ns")
        bar.grid_propagate(False)
        bar.grid_columnconfigure(0, weight=1)
        bar.grid_rowconfigure(5, weight=1)

        logo = ctk.CTkImage(self.bridge.create_tray_image(), size=(36, 36))
        ctk.CTkLabel(
            bar, text="  WLAN-Brücke", image=logo, compound="left",
            font=ctk.CTkFont(size=17, weight="bold"), text_color=TEXT,
        ).grid(row=0, column=0, padx=16, pady=(20, 24), sticky="w")

        self._nav: dict[str, ctk.CTkButton] = {}
        for row, name in enumerate(PAGES, start=1):
            button = ctk.CTkButton(
                bar, text=name, anchor="w", height=38, corner_radius=8,
                font=ctk.CTkFont(size=14), command=lambda n=name: self.show_page(n),
            )
            button.grid(row=row, column=0, padx=12, pady=3, sticky="ew")
            self._nav[name] = button

        status = ctk.CTkFrame(bar, fg_color="transparent")
        status.grid(row=6, column=0, padx=16, pady=16, sticky="sew")
        self._server_status = self._status_label(status)
        self._phone_status = self._status_label(status)

    @staticmethod
    def _status_label(parent: Any) -> tuple[ctk.CTkLabel, ctk.CTkLabel]:
        line = ctk.CTkFrame(parent, fg_color="transparent")
        line.pack(fill="x", pady=3)
        dot = ctk.CTkLabel(line, text="●", width=16, font=ctk.CTkFont(size=14))
        dot.pack(side="left", anchor="n")
        label = ctk.CTkLabel(
            line, text="", justify="left", anchor="w", wraplength=140,
            font=ctk.CTkFont(size=12), text_color=MUTED,
        )
        label.pack(side="left", fill="x", padx=(6, 0))
        return dot, label

    def show_page(self, name: str) -> None:
        for page_name, page in self.pages.items():
            active = page_name == name
            if active:
                page.grid(row=0, column=1, sticky="nsew", padx=24, pady=20)
            else:
                page.grid_remove()
            self._nav[page_name].configure(
                fg_color=ACCENT if active else "transparent",
                hover_color=ACCENT_HOVER if active else SUBTLE_HOVER,
                text_color="#FFFFFF" if active else TEXT,
            )

    # --- Übersicht ------------------------------------------------------------

    def _build_overview(self) -> ctk.CTkFrame:
        page = ctk.CTkFrame(self, fg_color="transparent")
        page.grid_columnconfigure((0, 1), weight=1, uniform="spalten")
        page.grid_rowconfigure(2, weight=1)

        self._drop = ctk.CTkFrame(
            page, fg_color=DROP, border_color=ACCENT, border_width=2, corner_radius=14
        )
        self._drop.grid(row=0, column=0, columnspan=2, sticky="ew")
        self._drop_title = ctk.CTkLabel(
            self._drop, text="", font=ctk.CTkFont(size=18, weight="bold"), text_color=TEXT
        )
        self._drop_title.pack(pady=(22, 2))
        self._drop_hint = ctk.CTkLabel(
            self._drop, text="", font=ctk.CTkFont(size=13), text_color=MUTED
        )
        self._drop_hint.pack(pady=(0, 12))
        buttons = ctk.CTkFrame(self._drop, fg_color="transparent")
        buttons.pack(pady=(0, 20))
        for text, command in (
            ("Dateien wählen…", self._pick_files),
            ("Ordner wählen…", self._pick_folder),
            ("Zwischenablage senden", self.bridge.send_clipboard_to_phone),
        ):
            small_button(buttons, text, command, main=True).pack(side="left", padx=5)

        self._outbox_list = self._list_card(
            page, 0, "Wartet auf das Handy", lambda: self.bridge.config.outbox_dir,
            "Nichts zu tun. Was du oben hineinziehst, erscheint hier, bis das Handy es "
            "gespeichert hat.",
        )
        self._history_list = self._list_card(
            page, 1, "Zuletzt empfangen", lambda: self.bridge.config.inbox_dir,
            "Noch nichts empfangen. Am Handy in einer beliebigen App auf „Teilen“ und "
            "dann auf „WLAN-Brücke“ tippen.",
        )
        return page

    def _list_card(
        self, page: Any, column: int, title: str, folder: Callable[[], Path], empty_text: str
    ) -> RowList:
        header = ctk.CTkFrame(page, fg_color="transparent")
        pad = (0, 8) if column == 0 else (8, 0)
        header.grid(row=1, column=column, sticky="ew", pady=(18, 6), padx=pad)
        ctk.CTkLabel(
            header, text=title, font=ctk.CTkFont(size=15, weight="bold"), text_color=TEXT
        ).pack(side="left")
        small_button(
            header, "Ordner öffnen", lambda: self.bridge.open_path_in_explorer(folder())
        ).pack(side="right")
        box = RowList(page, empty_text)
        box.grid(row=2, column=column, sticky="nsew", padx=pad)
        return box

    def _refresh(self) -> None:
        self._refreshed_at = time.monotonic()
        self._refresh_status()
        self._refresh_pairing()

        outbox = list(self.bridge.outbox_manager.latest)
        if outbox != self._shown_outbox:
            self._shown_outbox = outbox
            self._outbox_list.show([
                (row["title"], row["detail"], "Entfernen", lambda ids=row["ids"]: self._remove(ids))
                for row in group_outbox(outbox)
            ])

        entries = self.bridge.history.entries()
        if entries != self._shown_history:
            self._shown_history = entries
            self._history_list.show([self._history_row(entry) for entry in entries])

    def _history_row(self, entry: dict[str, Any]) -> Row:
        path = Path(entry["path"])
        detail = format_time(entry["time"])
        title = entry["title"]
        if entry["kind"] == "backup":
            n = entry["count"]
            title = "1 Aufnahme gesichert" if n == 1 else f"{n} Aufnahmen gesichert"
            detail += f" · {entry['device']}"
        elif entry["kind"] == "text":
            detail += " · Text"
            return title, detail, "Öffnen", lambda: self.bridge.open_path_in_explorer(path)
        return title, detail, "Zeigen", lambda: self._reveal(path)

    def _reveal(self, path: Path) -> None:
        if path.exists():
            winint.show_in_explorer(path)
        elif path.parent.exists():
            self.bridge.open_path_in_explorer(path.parent)
        else:
            self.bridge.open_path_in_explorer(self.bridge.config.base_dir)

    def _refresh_status(self) -> None:
        dot, label = self._server_status
        error = self.bridge.server_error
        dot.configure(text_color=ERROR_COLOR if error else OK_COLOR)
        address = f"{self.bridge.get_preferred_ip()}:{self.bridge.config.get('port')}"
        label.configure(text=error or f"Bereit unter\n{address}")

        devices = self.bridge.ws_manager.connected_devices()
        dot, label = self._phone_status
        dot.configure(text_color=OK_COLOR if devices else OFF_COLOR)
        label.configure(
            text=f"{', '.join(devices)} verbunden" if devices else "Kein Handy verbunden"
        )

        status = self.bridge.copy_status
        combo = self.bridge.config.get("hotkey") if self.bridge.hotkey_active else ""
        hint = "Sie erscheinen in der App unter „Vom PC“."
        if combo:
            hint += f" Zwischenablage auch mit {winint.hotkey_label(combo)}."
        self._drop_title.configure(text=status or "Dateien oder Ordner hierher ziehen")
        self._drop_hint.configure(text="Einen Moment…" if status else hint)

    def _remove(self, ids: list[str]) -> None:
        def run() -> None:
            for item_id in ids:
                # Immer ins Archiv, nie löschen: Es könnte das einzige Exemplar sein.
                self.bridge.outbox_manager.ack_item(item_id, always_archive=True)

        threading.Thread(target=run, daemon=True).start()

    def _pick_files(self) -> None:
        paths = filedialog.askopenfilenames(parent=self, title="Dateien ans Handy senden")
        self.bridge.send_paths_in_background([Path(p) for p in paths])

    def _pick_folder(self) -> None:
        folder = filedialog.askdirectory(parent=self, title="Ordner ans Handy senden", mustexist=True)
        if folder:
            self.bridge.send_paths_in_background([Path(folder)])

    def _enable_drop(self) -> None:
        try:
            self.TkdndVersion = TkinterDnD._require(self)
        except (RuntimeError, OSError) as exc:
            self.bridge.logger.warning("Drag & Drop nicht verfügbar: %s", exc)
            return
        # Das ganze Fenster nimmt Dateien an, nicht nur das markierte Feld.
        self.drop_target_register(DND_FILES)
        self.dnd_bind("<<Drop>>", self._on_drop)
        self.dnd_bind("<<DropEnter>>", lambda e: self._highlight_drop(True, e))
        self.dnd_bind("<<DropLeave>>", lambda e: self._highlight_drop(False, e))

    def _highlight_drop(self, active: bool, event: Any) -> str:
        self._drop.configure(border_width=4 if active else 2)
        return event.action

    def _on_drop(self, event: Any) -> str:
        self._highlight_drop(False, event)
        self.show_page("Übersicht")
        self.bridge.send_paths_in_background([Path(p) for p in self.tk.splitlist(event.data)])
        return "copy"  # nie verschieben, das Original bleibt

    # --- Koppeln --------------------------------------------------------------

    def _build_pairing(self) -> ctk.CTkFrame:
        page = ctk.CTkFrame(self, fg_color="transparent")
        self._title(page, "Handy koppeln").pack(anchor="w")
        ctk.CTkLabel(
            page, justify="left", text_color=MUTED, font=ctk.CTkFont(size=13),
            text="In der App auf „QR-Code scannen“ tippen und diesen Code scannen.\n"
                 "Die normale Handykamera öffnet stattdessen die Weboberfläche im Browser.",
        ).pack(anchor="w", pady=(4, 14))

        card = ctk.CTkFrame(page, fg_color="#FFFFFF", corner_radius=12)
        card.pack(anchor="w")
        self._qr_label = ctk.CTkLabel(card, text="")
        self._qr_label.pack(padx=14, pady=14)

        row = ctk.CTkFrame(page, fg_color="transparent")
        row.pack(anchor="w", pady=(14, 0))
        ctk.CTkLabel(row, text="Adresse des PCs:", text_color=TEXT).pack(side="left", padx=(0, 8))
        self._ip_menu = ctk.CTkOptionMenu(
            row, values=[""], command=self._choose_ip, fg_color=SUBTLE, button_color=SUBTLE,
            button_hover_color=SUBTLE_HOVER, text_color=TEXT,
        )
        self._ip_menu.pack(side="left", padx=(0, 8))
        small_button(row, "Link kopieren", self._copy_link).pack(side="left")
        ctk.CTkLabel(
            page, justify="left", text_color=MUTED, font=ctk.CTkFont(size=12),
            text="Findet die App den PC nicht, hier eine andere Adresse wählen und neu scannen.",
        ).pack(anchor="w", pady=(6, 0))
        return page

    def _refresh_pairing(self) -> None:
        candidates = self.bridge.get_local_ipv4_candidates()
        preferred = self.bridge.get_preferred_ip()
        if preferred not in candidates:
            candidates.insert(0, preferred)
        self._ip_menu.configure(values=candidates)
        self._ip_menu.set(preferred)

        link = self.bridge.pairing_url(preferred)
        if link == self._shown_link:
            return
        self._shown_link = link
        code = qrcode.QRCode(box_size=12, border=1)
        code.add_data(link)
        code.make(fit=True)
        image = code.make_image(fill_color="black", back_color="white").convert("RGB")
        self._qr_label.configure(
            image=ctk.CTkImage(image, size=(image.width // 2, image.height // 2))
        )

    def _choose_ip(self, chosen: str) -> None:
        # Die automatisch erkannte Adresse nicht festschreiben, sonst zeigt der
        # QR-Code nach einem IP-Wechsel die alte.
        automatic = self.bridge.get_local_ipv4_candidates()[0]
        self.bridge.config.set("override_ip", "" if chosen == automatic else chosen)
        self.bridge.update_tray_state()
        self._refresh()

    def _copy_link(self) -> None:
        pyperclip.copy(self._shown_link)

    # --- Einstellungen --------------------------------------------------------

    def _build_settings(self) -> ctk.CTkScrollableFrame:
        page = ctk.CTkScrollableFrame(
            self, fg_color="transparent",
            scrollbar_button_color=SUBTLE_HOVER, scrollbar_button_hover_color=MUTED,
        )
        self._title(page, "Einstellungen").pack(anchor="w", pady=(0, 6))
        config = self.bridge.config

        def option(key: str, default: bool) -> tuple[Callable[[], bool], Callable[[bool], None]]:
            return (lambda: bool(config.get(key, default))), (lambda on: config.set(key, on))

        section = self._section(page, "Speicherort")
        self._base_dir = ctk.CTkLabel(
            section, text=str(config.base_dir), anchor="w", text_color=TEXT, font=ctk.CTkFont(size=13)
        )
        self._base_dir.pack(fill="x", padx=14, pady=(10, 0))
        row = ctk.CTkFrame(section, fg_color="transparent")
        row.pack(anchor="w", padx=14, pady=(6, 12))
        small_button(row, "Ändern…", self._change_base_dir).pack(side="left", padx=(0, 6))
        small_button(
            row, "Öffnen", lambda: self.bridge.open_path_in_explorer(config.base_dir)
        ).pack(side="left")

        if winint.IS_WINDOWS:
            section = self._section(page, "Windows")
            self._switch(section, "Mit Windows starten", "Startet im Hintergrund, ohne Fenster.",
                         winint.is_autostart_enabled, self.bridge.set_autostart)
            self._switch(section, "Im Explorer unter „Senden an“ anzeigen",
                         "Rechtsklick auf Datei oder Ordner → Weitere Optionen anzeigen → Senden an.",
                         option("send_to_menu", True)[0], self.bridge.set_send_to_menu)

        section = self._section(page, "Empfangen")
        self._switch(section, "EXIF und GPS aus Fotos und Videos entfernen",
                     "Das Aufnahmedatum bleibt als Dateidatum erhalten.", *option("strip_exif", True))
        self._switch(section, f"Fotos verkleinern (max. {config.get('max_image_px')} Pixel)", "",
                     *option("resize_images", False))
        self._switch(section, "Text vom Handy in die Zwischenablage legen", "",
                     *option("incoming_text_to_clipboard", True))
        self._switch(section, "Ordner nach jeder Übertragung öffnen", "",
                     *option("open_folder_on_session_end", False))

        section = self._section(page, "Senden")
        self._switch(section, "Gesendete Dateien aufheben",
                     "Im Ordner „An-Handy\\Gesendet“. Sonst werden sie nach dem Senden gelöscht.",
                     *option("archive_sent_outbox", True))

        section = self._section(page, "Foto-Sicherung")
        self._switch(section, "EXIF und GPS auch aus gesicherten Fotos entfernen",
                     "Aus: Die Sicherung enthält unveränderte Originale.",
                     *option("strip_exif_backup", False))
        row = ctk.CTkFrame(section, fg_color="transparent")
        row.pack(anchor="w", padx=14, pady=(2, 12))
        small_button(row, "Ordner öffnen", self._open_backup).pack(side="left", padx=(0, 6))
        small_button(row, "Am PC gelöschte Fotos erneut sichern", self._forget_deleted).pack(side="left")

        section = self._section(page, "Sicherheit und Erweitertes")
        row = ctk.CTkFrame(section, fg_color="transparent")
        row.pack(anchor="w", padx=14, pady=12)
        small_button(row, "Neues Token erzeugen…", self._in_thread(self.bridge.renew_token)).pack(
            side="left", padx=(0, 6))
        small_button(row, "config.json", lambda: self.bridge.open_path_in_explorer(
            self.bridge.CONFIG_PATH)).pack(side="left", padx=(0, 6))
        small_button(row, "Protokoll", lambda: self.bridge.open_path_in_explorer(
            self.bridge.LOG_PATH)).pack(side="left")

        ctk.CTkLabel(
            page, text=f"Version {self.bridge.VERSION}", text_color=MUTED, font=ctk.CTkFont(size=12)
        ).pack(anchor="w", pady=(12, 4))
        return page

    @staticmethod
    def _title(parent: Any, text: str) -> ctk.CTkLabel:
        return ctk.CTkLabel(
            parent, text=text, font=ctk.CTkFont(size=20, weight="bold"), text_color=TEXT
        )

    @staticmethod
    def _section(page: Any, title: str) -> ctk.CTkFrame:
        ctk.CTkLabel(
            page, text=title, text_color=MUTED, font=ctk.CTkFont(size=13, weight="bold")
        ).pack(anchor="w", pady=(12, 4))
        card = ctk.CTkFrame(page, fg_color=CARD, corner_radius=12)
        card.pack(fill="x", padx=(0, 8))
        return card

    @staticmethod
    def _switch(
        parent: Any, text: str, hint: str, read: Callable[[], bool], write: Callable[[bool], None]
    ) -> None:
        switch = ctk.CTkSwitch(
            parent, text=text, font=ctk.CTkFont(size=13), text_color=TEXT, progress_color=ACCENT
        )

        def toggled() -> None:
            wanted = bool(switch.get())
            # Im Thread, weil z. B. „Senden an“ einen Moment dauert.
            threading.Thread(target=write, args=(wanted,), daemon=True).start()

        if read():
            switch.select()
        switch.configure(command=toggled)
        switch.pack(anchor="w", padx=14, pady=(10, 0 if hint else 10))
        if hint:
            ctk.CTkLabel(
                parent, text=hint, text_color=MUTED, font=ctk.CTkFont(size=11), height=16
            ).pack(anchor="w", padx=(60, 14), pady=(0, 10))

    @staticmethod
    def _in_thread(action: Callable[[], Any]) -> Callable[[], None]:
        return lambda: threading.Thread(target=action, daemon=True).start()

    def _change_base_dir(self) -> None:
        folder = filedialog.askdirectory(
            parent=self, title="Neuer Speicherort", initialdir=str(self.bridge.config.base_dir)
        )
        if not folder:
            return
        try:
            self.bridge.change_base_dir(Path(folder))
        except OSError as exc:
            self.bridge.logger.error("Speicherort nicht nutzbar: %s", exc)
            self.bridge.tray_notify("Speicherort nicht geändert", str(exc)[:200])
        self._base_dir.configure(text=str(self.bridge.config.base_dir))

    def _open_backup(self) -> None:
        folder = self.bridge.config.backup_dir
        folder.mkdir(parents=True, exist_ok=True)
        self.bridge.open_path_in_explorer(folder)

    def _forget_deleted(self) -> None:
        def run() -> None:
            n = self.bridge.backup_store.forget_deleted()
            self.bridge.tray_notify(
                "Foto-Sicherung",
                f"{n} Aufnahme(n) werden bei der nächsten Sicherung erneut geholt."
                if n else "Es fehlt nichts, alle gesicherten Dateien sind noch da.",
            )

        self._in_thread(run)()
