# Voxy

Voxy is an LoD rendering mod for minecraft.

Voxy dessine le terrain lointain en niveaux de détail (LoD). Il remplace les chunks
absents au-delà de la distance de rendu par une grille LoD.

## Le portage

Ce dépôt est un fork de Killian (PandaRouxGK). La branche de travail est `port/26.4`.
Elle porte Voxy de Minecraft 26.3 vers Minecraft 26.4 sur Fabric, avec le backend
Vulkan de RenderPearl. Rien n'est fusionné dans la branche par défaut (`dev`).

## L'amont

- Mod d'origine : Voxy, par MCRcortex (https://modrinth.com/mod/voxy), licence
  « Copyright 2025 MCRcortex, all rights reserved » (voir `LICENSE.md`).
- Base du fork : `PandaRouxGK/vulxy`, lui-même fork de `Flomaster7/vulxy`, branche
  `vulkan-support`.
- Code Vulkan repris de `vistaero/Voxyrium` : le cœur `me.cortex.voxy.client.core.vk`,
  le backend graphique, le model bakery, les buffers et les shaders Vulkan.
- Ajouté par ce port : `VulkanDevicePatcher`, `MixinVulkanBackend`, le rendu dynamique,
  le ring de descripteurs, l'adaptation 26.4 et le repli quand le device ne peut pas
  être étendu.

## Versions du parc

Minecraft 26.4, Fabric Loader 0.20.1, Fabric API 0.169.3+26.4, Sodium
mc26.4-0.9.4-fabric, Java 25, backend Vulkan, GPU Intel Arc A750 (Mesa 26.2.4).
Ce dépôt déclare Loom 1.20.1 dans `gradle.properties`, et non 1.19.7.

## Build

```sh
export JAVA_HOME=../../tools/jdk-25
./gradlew build
```

Le jar sort dans `build/libs/voxy-0.2.20-beta-<sha>.jar`.

## Ancien jar du portage initial

- Fichier : `build/libs/voxy-0.2.20-beta-840da57.jar`
- Taille : 12 869 150 octets
- SHA-256 : `e526f1d65fac7f1cb0fbadd101d0e61d1fc7acb51cf6f5b25665e19016b960c0`

Pour utiliser Iris, compilez la version actuelle du projet.

## Changements du port

- `840da57f` — emprunte le gestionnaire d'état OpenGL du backend OpenGL de Minecraft.
- `7a03132c` — Voxy garde lui-même le ring de profondeur des faces (masquage des
  faces cachées de la planète cube).
- `e33835c5` — journalise le câblage du masque de faces dans la passe de setup.
- `61e0ec10` — note le résultat de l'eau et expose le masquage des faces de planète.
- `cc06b259` — agrandit les quads d'eau de deux cellules pour fermer la nappe.
- `63203161` — ajoute le script de mesure de l'eau, reproductible.
- `9a70e0e8` — `voxy.debugWaterOnly` peint les quads d'eau.

## Tests en jeu

Tout est mesuré sur Minecraft 26.4, Vulkan, Intel Arc A750, avec la ligne
`Voxy VK stats` ou une capture. Détail complet dans `docs/VULKAN_PORT.md`.

- Démarrage : le client annonce `Using graphics backend Vulkan`, Voxy adopte le
  `VkDevice` de Minecraft, le terrain LoD est dessiné sans erreur.
- Redimensionnement : 320x240, 1920x1080, 1280x720, 854x480. Chaque capture a la
  taille demandée et `vramUsedMb` reste à 3439 Mo sur les quatre essais.
- Vol long : 4500 blocs parcourus. fps 59,6 au départ, 30,0 en vol (plafond 30 Hz
  mesuré à 150 images en 5 s), 51,8 fps après une reconnexion. La VRAM monte de
  73 Mo puis revient à 3439 Mo.
- Aller-retour de monde, deux fois : un seul cœur Vulkan à la fois, aucune exception.
- Soak de 3,5 min : 15 lignes d'erreur, toutes Realms et authentification hors ligne.
  Zéro ligne Voxy, zéro erreur de validation.
- Repli `-Dvoxy.patchVulkanDevice=false` : pas de LoD, un avertissement clair, monde
  jouable.
- Eau, aux mêmes caméras, comptée par `tools/voxywater.py` : 0,25 cellule → 109 pixels
  sombres à hauteur d'œil et 80 du dessus ; 0,5 → 86 et 5 ; 1,0 → 41 et 2 ;
  2,0 cellules (la valeur livrée) → 2 et 0.
- Masque de faces : 0 fragment rejeté à l'indice de face 0. Branche forcée :
  308 410 à 409 920 fragments rejetés par passe, moyenne 335 557 sur 179 passes ;
  22 655 pixels sur 248 000 changent à hauteur d'œil.

Non vérifié : un vrai redimensionnement par le compositeur (seulement `/voxyresize`),
le rendu LoD au-delà d'une distance de rendu de 5, et la
machine du rapport d'eau (Arc B580 sous Windows).

## Iris sous Vulkan

Iris est facultatif. Pour Minecraft 26.4, utilisez [Iris 1.12.3 pour Fabric](https://modrinth.com/mod/iris/version/1.12.3%2B26.4-fabric)
ou une version ultérieure compatible. Dans Complementary, désactivez **Border Fog**
pour réduire la bande de brouillard à la limite du terrain proche.

Voxy dessine le terrain distant avec ses propres shaders après la dernière passe d’Iris.
Le brouillard de Voxy reprend la couleur du ciel du pack. L’éclairage et les ombres
du pack ne s’appliquent pas au terrain distant. Consultez les
[notes sur le rendu avec Iris](docs/VULKAN_PORT.md#optional-iris-support-on-vulkan).

## Ce qui reste ouvert

- L'eau : deux quads se recouvrent sur la bande élargie, donc l'eau est mélangée deux
  fois et la nappe lointaine lit 4/255 plus sombre en rouge. Le vrai correctif est
  d'émettre les cellules manquantes dans le mesher. Non fait.
- 2 pixels sombres restent à hauteur d'œil et 0 du dessus ; ils sont sur le terrain,
  pas sur la nappe.
- F3 : aucune entrée Voxy dans l'écran de débogage. La ligne de log est le seul relevé.
- Chunky : aucun hook de pré-génération.
- Budget mémoire : `vramUsedMb` demande `VK_EXT_memory_budget`.

## Rappel

Rien n'est fusionné dans la branche par défaut. Ce fork vit sur `port/26.4`, et le
README décrit cet état, pas une version publiée.

## Flat water pass (unfinished)

The flat ocean pass (`me.cortex.voxy.client.core.rendering.building.FlatWaterQuads`, shaders in
`assets/voxy/shaders/flatwater/`) records four flat quads per cooked water section and draws them into
`viewport.colourSSAO`. It is **off by default** (`-Dvoxy.flatWaterPass=true` to enable) and it is
**unfinished**: with 1 304 instances, a cloned pipeline, no depth or stencil test and an unconditional
fragment, it still paints no pixel. Do not rely on it.
