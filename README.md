# Ashigaru

Inoffizieller Linux-Client für DJI-RS-Gimbals, in Rust.

**Dieses Projekt ist nicht mit DJI verbunden und wird von DJI weder unterstützt noch geprüft.** DJI und Ronin sind Marken
ihrer Inhaber. Das Repo enthält weder Code von DJI noch die App. Nutzung auf eigene Gefahr.

## Unterstützte Modelle

| Modell | Stand |
|---|---|
| RS 4 Mini | getestet: Verbinden, Status lesen |
| RS 3, RS 3 Mini | nicht getestet, laut anderen Projekten sehr ähnliches Protokoll |
| Andere RS- und Ronin-Modelle | nicht getestet, werden zum Ausprobieren angeboten |

Die App zeigt bei ungetesteten Modellen einen Hinweis. Meldet ein Gimbal keine Lage, sind Ziele nicht nutzbar, der Stick
wird trotzdem angeboten. Es ist immer nur ein Gimbal gleichzeitig verbunden.

## Starten

```sh
cargo run --release                 # Oberfläche
cargo run --release -- --simulate   # Oberfläche ohne Gimbal
cargo run --release -- scan         # Gimbals in Reichweite
cargo run --release -- cameras      # Kameras für das Livebild, schaltet keine ein
cargo run --release -- status       # Lage und Aufnahmestatus, bei mehreren Gimbals mit Adresse
```

Voraussetzungen: Rust ab 1.88, BlueZ, `libdbus`, `libgphoto2`, zum Bauen auch `clang`. Der Gimbal nimmt nur eine Verbindung an, also vorher die Ronin-App
schließen. `packaging/install.sh` installiert Programm und Startmenü-Eintrag nach `~/.local` (ohne sudo).

## Bedienung

| Eingabe | Wirkung |
|---|---|
| Stick, Pfeiltasten, WASD | Pan und Tilt |
| Im Kamerabild ziehen | Pan und Tilt, je weiter desto schneller. Loslassen stoppt |
| Hebel, Q und E | Rollen |
| Klick in die Karte, dann „Anfahren“ | absolute Position |
| Leertaste, Esc | Stopp |
| F | Großbild ein und aus |

## Kamerabild

Der Gimbal überträgt kein Bild. Die Kamera braucht eine eigene Verbindung zum PC. Links im Fenster stehen zur Wahl:

| Weg | Geeignet für |
|---|---|
| Videogerät (V4L2) | Kameras im Webcam-Modus, HDMI-Grabber, Webcams. Formate: MJPEG, YUYV, NV12 |
| WLAN (Sony, PTP/IP) | ZV-E10, A7C und ähnlich alte Sony-Kameras mit PC-Fernbedienung |
| USB-Fernsteuerung (libgphoto2) | Kameras mit Livebild in der [Liste von gphoto2](http://gphoto.org/proj/libgphoto2/support.php) |

**Sony ZV-E10 per USB:** Kabel abziehen, „USB-Streaming“ an der Kamera starten, Kabel wieder einstecken. Alternativ
„PC-Fernbedienung“ über USB einschalten. Im Modus MTP gibt es kein Livebild.

**Sony ZV-E10 per WLAN:**

1. MENU → Netzwerk → Smartph.Verbindung → SmartphoneVerbind. → Aus
2. MENU → Netzwerk → PC-FernbedienungF.: PC-Fernbedienung → Ein, PC-FernbedienungV. → Wi-Fi-ZugrPkt-Verb.
3. MENU → Netzwerk → Wi-Fi-Einstellungen: mit demselben Netz verbinden, in dem der PC ist
4. MENU → Netzwerk → PC-FernbedienungF. → Kopplung, dann in Ashigaru verbinden und an der Kamera OK drücken

Mit „Wi-Fi Direct“ geht es auch ohne Router, dann muss der PC ins WLAN der Kamera. „Standb. Speicherziel“ vorher auf
„Nur Kamera“ stellen, denn Ashigaru lädt keine Fotos herunter. „Im Netz suchen“ probiert im eigenen /24-Netz Port 15740
durch, nur auf Knopfdruck. Die Verbindung ist unverschlüsselt.

Stand: Mit künstlichen Bildern getestet, **noch mit keiner echten Kamera**.

Keine Kamera startet von selbst. Bilder bleiben im Arbeitsspeicher und werden weder gespeichert noch gesendet. Kommt
1,5 s lang kein neues Bild, steht „Bild steht“ darauf. Über die USB-Fernsteuerung werden nur Vorschaubilder abgerufen.

### Kamera einstellen und zoomen (Sony über WLAN)

Unter dem Bild erscheint eine Leiste, sobald die Kamera ihre Einstellungen meldet:

- **Mausrad im Bild**: hoch zoomt heran, runter zurück. Jede Raste zoomt 0,15 s, mehrere Rasten addieren sich (höchstens 1 s).
- **Strg oder Shift + Mausrad im Bild**: Schärfe fern (hoch) oder nah (runter). Geht nur, wenn die Kamera auf Fokus
  Manuell oder DMF steht. Ebenso die Knöpfe **Fokus nah / fern**.
- Im Kamerabereich unter „Zoom und Fokus mit dem Mausrad“: **Zoomtempo** (Stufe 1–8, die Kamera begrenzt auf ihren
  Höchstwert aus 0xD25E; meldet sie keinen, bleibt es bei 1), **Zoom pro Raste** und **Fokusschritt pro Raste**.
- **− Weit / Tele +** (oder die Tasten − und +): zoomt, solange du hältst. Kommt 0,3 s lang keine Anfrage,
  sendet das Programm selbst „Zoom stopp“. Beim Trennen auch.
- **Zoomart**: Nur optisch, Klarbild-Zoom oder Digitalzoom. Mit dem Kit-Objektiv (kein Motorzoom) zoomt die ZV-E10
  nur, wenn hier Klarbild- oder Digitalzoom eingestellt ist.
- **Kamera-Einstellungen** öffnet einen eigenen Bereich neben dem Bild, mit Suchfeld und allen Einstellungen, die
  die Kamera meldet, nach Gruppen: Belichtung, Farbe, Fokus, Zoom, Film, Foto, Kamera. Einstellungen, deren Code
  nicht bekannt ist, stehen unter „Weitere (nur Anzeige)“ und werden nie geändert.

**Präzise: Zoom und Fokus** (im Kamerabereich): zwei Leisten. Ziehen und loslassen, dann fährt die Kamera dorthin.
Sony hat dafür keinen direkten Befehl. Das Programm zoomt deshalb in kurzen Stößen bzw. geht Fokusschritte und
prüft nach jedem, wo die Kamera steht. Die Zoomstellung kommt etwa eine Sekunde verspätet, darum dauert das ein paar
Sekunden. Grenzen: höchstens 8 Zoomstöße bzw. 80 Fokusschritte. Bewegt sich der Fokus dreimal nicht, wird
abgebrochen. Jeder Griff an Zoom oder Fokus bricht die Fahrt ab. Werte mit Stufen (Blende, Zeit, ISO, Korrektur,
Farbtemperatur) haben im Kamerabereich einen Schieberegler über alle Stufen, die die Kamera gerade anbietet.

Verwendet werden nur die Sony-Befehle 0x9209 (Einstellungen lesen), 0x9205 (Wert setzen) und 0x9207 (Zoom, Fokusschritt 0xD2D1 bzw.
schrittweise ändern), und nur für die Einstellungen in `src/sony.rs`. Gesetzt werden nur Werte, die die Kamera
selbst als gerade erlaubt meldet. Nicht änderbar sind unter anderem: Moduswahlrad, PC/Kamera-Vorrang, USB-Strom,
Karte formatieren, Auslösen und Aufnahme.

Stand der Prüfung:

| Teil | Stand |
|---|---|
| Aufbau der Einstellungsliste (0x9209) | aus libgphoto2, alpha-wifi-liveview und ZVZoom übernommen, mit Testdaten geprüft, **nicht an deiner ZV-E10** |
| Zoom 0xD2DD (−1/0/+1) | an der ZV-1 gemessen (ZVZoom), **an der ZV-E10 vermutet** |
| Zoomart 0xD25F (1/3/4) | aus darkgrade, vermutet |
| Zoomstellung 0xD25D (unteres Byte), Fokusposition 0xE043 | ZVZoom (ZV-1) bzw. darkgrade, **an der ZV-E10 vermutet**. darkgrade sah eine a6700, deren Fokusposition sich nicht änderte |
| DRO, Bildeffekt, Blitzkorrektur, Sensorausschnitt u. a. | Codes aus libgphoto2, Werte teils roh angezeigt, vermutet |
| Fokusschritt 0xD2D1 (−7…7) | von darkgrade an a6700/FX2 gemessen, **an der ZV-E10 vermutet** |
| Wertnamen (Weißabgleich, Fokus …) | aus darkgrade/libgphoto2, vermutet. Unbekannte Werte erscheinen als „Wert 0x…“ |

Welche Einstellungen grau sind, entscheidet die Kamera: Im Automatikmodus lässt sie z. B. keine Blende zu.

## Sony-Kamera über Bluetooth

Ohne WLAN geht ein Teil über die Bluetooth-Fernbedienung der Kamera: Foto, Aufnahme, Zoom (halten, Tasten − und +,
Mausrad) und Fokus. Ein Bild gibt es so nicht. Einrichten unter Einstellungen → Kamerabild:

1. An der Kamera „Bluetooth-Fernbedienung“ auf Ein, dann unter Bluetooth „Kopplung“ starten.
2. In Ashigaru „Koppeln“. Danach genügt „Verbinden“.

Ungeprüft an der ZV-E10. Die Befehle stammen aus freemote und furble; Aufnahme, Zoom und Fokus sind dort als
Vermutung markiert. Die Kamera nimmt vielleicht nur eine Fernbedienung zugleich, dann kann der Gimbal sie nicht
auslösen, solange Ashigaru verbunden ist. Zoom und Fokus lassen nach 300 ms ohne Nachschub los.

## Person verfolgen

„Person verfolgen“ unter dem Bild, dann einen Rahmen um die Person ziehen. Das Programm sucht den Ausschnitt in
jedem neuen Bild wieder (Vorlagenvergleich auf einem verkleinerten Graubild, kein KI-Modell, nichts wird geladen
oder verschickt) und lenkt den Gimbal mit dem bekannten Stick-Befehl so, dass die Person an ihrem Platz im Bild
bleibt. Funktioniert mit jeder Kamera, die hier ein Bild liefert.

- Bewegt nur, wenn die Bewegung freigegeben ist, das Bild frisch ist und die Person gesehen wird. Deine Grenzen gelten.
- Eigenes Steuern (Tasten, Stick, Ziehen) hat Vorrang. Leertaste, Stopp, Kamera trennen oder „Verfolgung aus“ beenden sie.
- Ist die Person länger als die eingestellte Geduld weg, endet die Verfolgung und der Gimbal hält.
- Einstellbar unter Einstellungen → Personen-Verfolgung: Pan/Tilt einzeln, Höchsttempo, Reaktion, Ruhezone, Platz
  im Bild, Glättung, Suchbereich, Geduld, Aussehen nachlernen.
- Grenzen: Größenänderung (Person kommt näher) und Verdecken durch Ähnliches verkraftet das Verfahren schlecht. Bei
  WLAN-Livebild kommt das Bild etwas verzögert an, deshalb ist die Reaktion bewusst vorsichtig voreingestellt.

Das eingebaute ActiveTrack des Gimbals, Folgemodi, Folgetempo, Totzone, Motorstärke und Kalibrierung sind nicht
einstellbar: Die DJI-Befehle dafür sind unbekannt, und das Programm sendet keine unbekannten Befehle.

## Einstellungen

- **Gimbal:** Akkustand, Schlafmodus, Ausrichten von Hand
- **Steuerung:** Achsen umkehren, Tempo für Stick, Rollen und Ziele, Anlaufzeit, Feinfühligkeit, Zugweg im Bild
- **Grenzen:** Winkel für Pan, Tilt und Rollen. Sie gelten für Ziele und beim freien Steuern (abschaltbar)
- **Kamerabild:** Raster, WLAN-Kamera beim Start verbinden
- **Programm:** beim Start mit dem zuletzt gewählten Gimbal verbinden, Standardwerte

Gespeichert wird in `~/.config/ashigaru/settings.json`, darunter die Bluetooth-Adresse des zuletzt gewählten Gimbals,
die IP-Adresse der Kamera und eine zufällige Kennung für die Kopplung.

## Sicherheit

- Nach jedem Verbinden ist die Bewegung gesperrt, bis du sie freigibst.
- Gesendet werden kann nur, was in `protocol::Command` steht. Firmware-, Aktivierungs- und Reset-Befehle gibt es nicht.
- Der Stick stoppt 0,3 s nach der letzten Eingabe, auch wenn das Fenster hängt oder den Fokus verliert.
- Zielfahrten werden als Schritte von 1 s gesendet. Nach Stopp oder Verbindungsabbruch läuft höchstens der letzte
  Schritt aus. Bei hohem Ziel-Tempo ist das viel Weg: bei 90 °/s bis zu etwa 90°.
- Voreingestellt sind 25 % Stick-Tempo und 15 °/s Ziel-Tempo. Möglich sind bis zu 100 % und 90 °/s.
- Beim Beenden, bei Strg+C und bei SIGTERM werden erst Neutralwerte gesendet.
- Bricht der Funk während einer Stick-Bewegung ab, kann das Programm nichts mehr senden. Wie der Gimbal dann reagiert,
  ist **noch nicht geprüft**.
- Der Schlafmodus fragt vorher nach, denn ohne Motoren kann die Kamera wegkippen. Er sperrt außerdem die Bewegung.
- Grenzen beim freien Steuern sind eine Hilfe, kein Schutz: Der Gimbal meldet seine Lage nur etwa jede Sekunde, bei
  dazwischen wird sie geschätzt. Er kann einige Grad darüber hinausfahren. Bei Modellen ohne Lagedaten wirken sie nicht.
- Nicht einstellbar sind die Stopp-Zeit von 0,3 s, die Sperre nach dem Verbinden und die erlaubten Befehle.
- „Zentrieren“ ist ein einzelner Befehl. Tempo und Abbruch bestimmt der Gimbal.

## Herkunft und Lizenz

- Sony-Bluetooth-Fernbedienung: Bytewerte aus freemote (Apache-2.0) und furble (MIT), kein Code übernommen.

GPL-3.0-only. Das Protokollwissen stammt aus [rs4-remote](https://github.com/jonaskroedel/rs4-remote) (GPL-3.0), siehe
[PROTOCOL.md](PROTOCOL.md). Schlafmodus und Akkustand stammen aus
[rs3mini-bridge](https://github.com/b-rutledge-code/rs3mini-bridge) (MIT), das Sony-WLAN-Livebild aus
[alpha-wifi-liveview](https://github.com/z0rzi/alpha-wifi-liveview) (MIT) und libgphoto2 (LGPL-2.1). Sony-Einstellungscodes und Wertnamen aus [darkgrade](https://github.com/darkgrade/darkgrade) (Apache-2.0) und libgphoto2, Messwerte zum Zoom aus der Beschreibung von [ZVZoom](https://github.com/benfried/ZVZoom) (kein Code übernommen). Schriften: Adwaita Sans und Mono, Lizenz in `assets/FONTS-LICENSE`.
