# Publication sur le Play Store

## Construire

```bash
./gradlew bundleRelease
```

Le fichier à envoyer est `app/build/outputs/bundle/release/app-release.aab`. Il est signé avec la clé d'envoi (`~/.android-keys/milo-upload.jks`), dont le chemin et les mots de passe sont dans `~/.gradle/gradle.properties` (`MILO_UPLOAD_*`), hors du dépôt. Sans eux, la release sort non signée.

Avant chaque envoi, augmenter `versionCode` (et `versionName`) dans `app/build.gradle.kts` : le Play Store refuse un `versionCode` déjà envoyé.

## Identité

- Nom de paquet : `com.leodurand.milo`, définitif dès le premier envoi.
- Clé : activer **Play App Signing** au premier envoi. Google signe l'app distribuée ; la clé d'envoi ne sert qu'à prouver que l'envoi vient de nous, et peut être remplacée par Google si elle est perdue.

## Fiche

- Icône 512 × 512 : `store/icon-512.png`.
- À faire : image d'en-tête 1024 × 500, captures d'écran du téléphone, description.

## Formulaires de la Play Console

- **Politique de confidentialité** : URL publique obligatoire. L'app ne collecte rien, ne parle qu'à `milo.local` sur le réseau local.
- **Sécurité des données** : aucune donnée collectée ni partagée.
- **Service au premier plan** (`FOREGROUND_SERVICE_MEDIA_PLAYBACK`) : le lecteur de l'écran verrouillé, qui montre et commande la lecture de Milō. Google demande souvent une courte vidéo.
- **Accès à l'app** : l'app ne fait rien sans un Milō sur le réseau local. Le dire, avec une vidéo de l'app en marche, sinon l'examen peut la refuser comme non fonctionnelle.
- Classification du contenu, public cible.

## Compte personnel créé après novembre 2023

Un test fermé avec au moins 12 testeurs pendant 14 jours d'affilée est exigé avant la première publication en production.
