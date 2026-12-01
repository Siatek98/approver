[English](README.md)

# Approver

Hasło do `sudo` wpisywane na telefonie, tylko przez WireGuard. Gdy coś na komputerze (np. agent AI)
potrzebuje roota, telefon dostaje powiadomienie z **dokładnym poleceniem**; wpisujesz hasło i zatwierdzasz
albo odrzucasz.

    approver-sudo ufw status      # = SUDO_ASKPASS=approver-askpass sudo -A ufw status

## Jak to działa

1. `approver-sudo` uruchamia zwykłe `sudo -A`; sudo prosi o hasło program `approver-askpass`.
2. `approver-askpass` pyta serwer (`server/approver.py`) przez gniazdo uniksowe `$XDG_RUNTIME_DIR/approver.sock` (0600).
   Serwer sprawdza nadawcę (SO_PEERCRED): jego rodzicem musi być prawdziwe sudo (efektywny uid 0), a polecenie
   i folder odczytuje sam z `/proc`, więc na telefonie nie da się pokazać czegoś innego niż to, co sudo uruchomi.
3. Telefon (aplikacja Approver) czeka na prośby long-pollem i pokazuje powiadomienie. Hasło idzie z telefonu
   przez tunel WireGuard prosto do sudo: nie trafia do agenta, do logów ani na dysk. Prośba wygasa po 2 minutach.
   Złe hasło = sudo pyta ponownie, telefon pokazuje „Hasło było złe”.

## Tylko WireGuard

- serwer słucha wyłącznie na adresie wg0 (`APPROVER_HOST`, np. `10.0.0.1:8750`, domyślnie `127.0.0.1`) i przyjmuje tylko
  adresy z `APPROVER_NET` (np. `10.0.0.0/24`);
- każde zapytanie telefonu wymaga tokenu parowania (`~/.config/approver/token`, 0600; 10 złych prób = 10 min blokady);
- firewall musi przepuszczać port na wg0: `sudo ufw allow in on wg0 to any port 8750 proto tcp comment 'Approver WireGuard'`.

Bez WireGuarda telefon po prostu nie dosięga serwera i aplikacja to mówi.

## Instalacja

Adres i podsieć ustaw w `~/.config/approver/env` (wzór: `approver.env.example`).

    cp approver.service ~/.config/systemd/user/ && systemctl --user enable --now approver
    ln -sf "$PWD/bin/approver-sudo" "$PWD/bin/approver-askpass" ~/.local/bin/

Android (`android/`, Kotlin + Compose): adres i token są wbudowane z `android/secrets.properties`
(`approver.server=…`, `approver.token=…`, poza gitem), w aplikacji można je zmienić w Ustawieniach.

    cd android && JAVA_HOME=~/jdks/jdk-17.0.21+9 ~/gradle/gradle-8.9/bin/gradle assembleRelease
    # → app/build/outputs/apk/release/app-release.apk

Aplikacja blokuje zrzuty ekranu (FLAG_SECURE), nie zapisuje hasła i nasłuchuje w tle (usługa z cichym
powiadomieniem, startuje po restarcie telefonu; da się wyłączyć w Ustawieniach).

## Ograniczenia

Każdy program działający jako ten sam użytkownik może sam uruchomić `sudo -A` z własnym askpass i po Twoim
zatwierdzeniu dostać hasło. Na telefonie widać wtedy jednak prawdziwe polecenie, więc zatwierdzaj tylko to,
czego się spodziewasz. sudo zapamiętuje zatwierdzenie na kilka minut (`timestamp_timeout`) dla tego procesu.
