# Protokoll der DJI-RS-Gimbals (BLE)

Alles hier gilt für den **RS 4 Mini**, wenn nichts anderes dabeisteht.

| Modell | Stand |
|---|---|
| RS 4 Mini | Verbinden und Status bei uns bestätigt |
| RS 3 | Laut [DJI-Ronin-Bluetooth-Connector](https://github.com/aronesztergomi/DJI-Ronin-Bluetooth-Connector) gleiche GATT-Tabelle, gleiche Rahmen und Prüfsummen. Meldet dort keine Lage. Bewegung ist nur mit 04/0C belegt, nicht mit unserem Stick-Befehl 04/01 |
| RS 3 Mini | Laut [rs3mini-bridge](https://github.com/b-rutledge-code/rs3mini-bridge) gleiche GATT-Tabelle, Rahmen und Stick-Werte |
| Andere RS- und Ronin-Modelle | geraten |

- **bestätigt**: an unserem eigenen Gimbal gesehen
- **übernommen**: laut rs4-remote dort am Gerät oder im Mitschnitt belegt, von uns noch nicht nachgeprüft
- **geraten**: Vermutung

## GATT

| Punkt | Stand |
|---|---|
| Service `fff0`; `fff4` notify (0x0012), `fff5` write (0x0015), `fff3` write + notify (0x0017) | bestätigt |
| Zusätzlich HID-Service `1812` | bestätigt |
| Verbinden und Lesen der Tabelle ohne Pairing | bestätigt |
| Werbung mit Hersteller-ID `0x08AA` und Name `DJI RS4 MINI-…` | bestätigt |
| `fff4` abonnieren ohne Pairing | bestätigt |
| Schreiben auf `fff5` ohne Pairing | offen |
| Nur eine Verbindung gleichzeitig | übernommen |
| Zweck von `fff3` | unbekannt |

## Rahmen (DUML)

Empfang mit gültigen Prüfsummen: bestätigt. Dass der Gimbal unsere Rahmen annimmt: übernommen.

`55 | LEN | 04 | CRC8 | SRC | DST | SEQ (LE16) | TYPE | CSET | CID | PAYLOAD | CRC16 (LE)`

- `LEN` ist die Gesamtlänge (13 + Payload).
- CRC8 über die ersten 3 Byte: Start `0x77`, Polynom `0x8C` (reflektiert).
- CRC16 über alles davor: Start `0x3692`, Polynom `0x8408` (reflektiert).
- Unsere Tests bauen zwei veröffentlichte Rahmen aus Mitschnitten Byte für Byte nach.
- Die Sequenznummer zählt über alle Rahmen hoch.

## Befehle, übernommen

| Befehl | DST | CSET/CID | Payload |
|---|---|---|---|
| Stick | 04 | 04/01 | Tilt, Roll, Pan als u16 (364 bis 1684, Mitte 1024), `00 00 02` |
| Absolute Position | 04 | 04/14 | Pan, Roll, Tilt als i16 in 0,1°, `05`, Zeit in 0,1 s |
| Zentrieren | 04 | 04/4C | `fe 01` |
| Video an / aus | E4 | 1C/A2 | `03 00` / `04 00` |
| Foto | E4 | 1C/A2 | `01 00` |
| Von Hand ausrichten | 04 | 04/0F | 3 Rahmen: `14 01 x`, `15 01 x`, `16 01 00` |
| Schlafen / Aufwecken | 04 | 04/0F | `23 01 11` / `23 01 10`, nur am RS 3 Mini belegt |

- Roll wird bei absoluten Positionen ignoriert.
- Zeit `0` nie senden: Laut rs4-mini-kit addieren sich die Bewegungen dann und können überlaufen.
- Kurze, überlappende Wegpunkte (alle 0,5 s, Dauer 1 s): **geraten**. Die App sendet beim Ziehen ähnlich.

## Meldungen

Beide kommen ohne vorherigen Befehl an, sobald `fff4` abonniert ist: bestätigt. Vorzeichen der Achsen und die Bedeutung
von Kamera-Byte 12: übernommen.

| Inhalt | CSET/CID | Payload |
|---|---|---|
| Lage, etwa 1 Hz | 04/05 | i16 in 0,1°: 1800 − Tilt, Roll, Pan |
| Kamera | 1C/01 | Byte 12 ist 2 während der Aufnahme |
| Schlaf | 04/27 | Byte 4, Bit 0: schläft. Nur am RS 3 Mini belegt |
| Schlaf (Antwort) | 04/0F | `00 23 01 11` schläft, `00 23 01 10` wach. Nur am RS 3 Mini belegt |
| Akku | 0D/02 | letztes Byte, 0 bis 100 %. Nur am RS 3 Mini belegt |

## Einstellungen (eigener Mitschnitt, RS 4 Mini mit Ronin-App)

Bestätigt am eigenen Gimbal: Jede Änderung in der App wurde mit Uhrzeit notiert und im HCI-Mitschnitt genau ein
Rahmen dazu gefunden. Der Gimbal antwortet mit demselben Wert und einer `00` davor.

| Einstellung | Senden 04/0F | Werte |
|---|---|---|
| Folgetempo | `41 01 x` | `54` langsam, `a8` mittel, `fc` schnell |
| Totzone | `42 01 x` | `54` klein, `a8` mittel, `fc` groß |
| Folgeverhalten | `96 01 x` | `00` sanft, `01` direkt |

- Antwort: 04/0F von 04 an 02, Typ `80`, Payload `00 <key> 01 <wert>`: bestätigt.
- Gerät E5 schickt 04/10 mit einer Liste ab `01 00`. Sie besteht aus mehreren Blöcken, wohl je Modus oder
  Profil; 41 und 42 stehen darin mehrfach mit verschiedenen Werten. Welcher Block gilt: **unbekannt**. Ashigaru
  liest die Liste deshalb nicht und zeigt nur Werte, die der Gimbal auf einen eigenen Befehl bestätigt hat.
- Schlüssel 23 in dieser Liste wechselt beim Einschlafen von `10` auf `11` und zurück: bestätigt am eigenen Gimbal.
- „Customized“ in der App: nicht mitgeschnitten, Ashigaru sendet keine anderen Werte als die drei oben.
- Wechsel PF → PTF am Gimbal änderte 01, 0c und 12 in der Liste, ohne Befehl der App: Bedeutung **geraten**,
  Ashigaru schreibt diese Schlüssel nicht.

Tracking-Aufsatz: Beim Starten und Stoppen am Gimbal (dreimal, Verbindung hielt durchgehend) änderte sich keine
Meldung außer Lage, Akku und 04/66, und die App sendete nichts außer ihren üblichen Abfragen. Die Ronin-App hat
keinen Schalter dafür. Ergebnis: Der Zustand wird über Bluetooth nicht gemeldet (bestätigt für diese Meldungen).

Offen: Push-Modus-Menü der App, Steuerung, Motorstärke, automatisches Einschlafen, Kalibrierung.

# Sony-Kamera über Bluetooth (Fernbedienung)

Quellen: freemote (Apache-2.0) und furble (MIT), kein Code übernommen. Nichts davon ist an unserer ZV-E10 geprüft.

| Was | GATT | Bytes | Stand |
|---|---|---|---|
| Dienst | `8000ff00-ff00-ffff-ffff-ffffffffffff` | | übernommen, beide Quellen |
| Befehl schreiben | `ff01` | | übernommen, beide Quellen |
| Meldungen | `ff02` | `02 3f xx` Fokus, `02 a0 xx` Auslöser, `02 d5 xx` Aufnahme; `20` an, `00` aus | übernommen, nur freemote |
| Foto | ff01 | `01 07`, `01 09`, `01 08`, `01 06` | übernommen, beide Quellen |
| Aufnahme an/aus | ff01 | `01 0f`, dann `01 0e` | übernommen, freemote, **geraten** |
| Zoom Tele | ff01 | `02 45 <10..8f>`, loslassen `02 44 00` | übernommen, freemote, **geraten** |
| Zoom Weit | ff01 | `02 47 <10..8f>`, loslassen `02 46 00` | übernommen, freemote, **geraten** |
| Fokus | ff01 | `02 6b <00..7f>` / `02 6d <00..7f>`, loslassen `02 6a 00` / `02 6c 00` | übernommen, freemote, **geraten**, Richtung unbekannt |

- Die Kamera verlangt eine Kopplung (furble). Bild gibt es über Bluetooth nicht.
