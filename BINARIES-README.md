# Femilaa binary assets (icon + splash)

The 77 binary resource files below (75 launcher-icon WebP files and
2 splash wordmark PNG files) are stored in this repository as a
base64-encoded zip, because the upload path used for this repo
only accepts UTF-8 text files. The decoded zip contains every
file at its exact repository path, byte for byte.

## Restore

From the repository root:

```sh
base64 -d femilaa-icon-splash-binaries.zip.b64 > femilaa-icon-splash-binaries.zip
unzip -o femilaa-icon-splash-binaries.zip
```

That recreates all 77 files under `app/src/main/res/`.

## Verify

- Zip size: 1451629 bytes
- Zip SHA-256: `a54975e453b11572629f516f862da4eb36498144f516ecc7c4b03008909f4603`
- Zip MD5: `eda45bb78a6850815596e9d259f72db3`
- Base64 file size: 1960976 bytes
- Base64 file SHA-256: `5a64320107553da83874e922d559109742c8101c29a52553a2d466fb02a05a7c`

```sh
sha256sum femilaa-icon-splash-binaries.zip
```

## Contents (77 files)

- `app/src/main/res/drawable-nodpi/splash_wordmark_dark.png` (5001 bytes, sha256 `7fa72483db2fad240f91ff6b02aca0f79ba2027f6b74ad2a1a57013a76c3819e`)
- `app/src/main/res/drawable-nodpi/splash_wordmark_light.png` (5008 bytes, sha256 `7702dc2dafb726be1f5fc4ab2eb81cbef37a705a76787121f052342eefdc4b0e`)
- `app/src/main/res/mipmap-hdpi/ic_icon_anglefish.webp` (4150 bytes, sha256 `13f80465f46ee07bbc228d5bef56e970a2267029f8c2db52a50b0b5f44b05edc`)
- `app/src/main/res/mipmap-hdpi/ic_icon_anglefish_foreground.webp` (16526 bytes, sha256 `bb71e97faadbc67aa4a791879ede0c2cb9a2679b3c835c2c11c0fb94cb8f340e`)
- `app/src/main/res/mipmap-hdpi/ic_icon_anglefish_round.webp` (5346 bytes, sha256 `d11068cb161b9a0c2ba6ca732886196f1c64cde54aede19dd71da5417983b0e0`)
- `app/src/main/res/mipmap-hdpi/ic_icon_anglemagic.webp` (4032 bytes, sha256 `5b6ccbce409349cddf56e1e889e605f90fa78e763ca544277dcc168ed5223ea0`)
- `app/src/main/res/mipmap-hdpi/ic_icon_anglemagic_foreground.webp` (15304 bytes, sha256 `54fb304cd133f55503773c728e4ea78395d02d3ea94239ae889041da4b96f296`)
- `app/src/main/res/mipmap-hdpi/ic_icon_anglemagic_round.webp` (5246 bytes, sha256 `600bf1378cfb7e71df6a78dd76b1a9c23bf7c1e3ea08fffa677791061dee04d1`)
- `app/src/main/res/mipmap-hdpi/ic_icon_butterfly.webp` (3136 bytes, sha256 `93e8ffe4b5c7e60d5ad3f818f87614837058542e542bb1deaf85b3c9bb62ab56`)
- `app/src/main/res/mipmap-hdpi/ic_icon_butterfly_foreground.webp` (11188 bytes, sha256 `1a39150bbae6903ff06493373080a2d0c561a8e82259379cdfcf83b92f248009`)
- `app/src/main/res/mipmap-hdpi/ic_icon_butterfly_round.webp` (4596 bytes, sha256 `209b3dae1d68538a15e9431fd8685755d8c8547083dfe84ebbd6d15ad174e197`)
- `app/src/main/res/mipmap-hdpi/ic_icon_feather.webp` (3932 bytes, sha256 `03c2d001e5910399c4eb9b57c142478dde78706731d87c4da4899ce0c6d0ab25`)
- `app/src/main/res/mipmap-hdpi/ic_icon_feather_foreground.webp` (15688 bytes, sha256 `90098aad99d0df71f7fe0ca536308a55fefe2478e9ac81f9424efa5364aa131a`)
- `app/src/main/res/mipmap-hdpi/ic_icon_feather_round.webp` (5058 bytes, sha256 `68f2d5e61de25819eee3bdf0455c8ba8836fe83f482d240a46df75b31d9146ee`)
- `app/src/main/res/mipmap-hdpi/ic_icon_prism.webp` (4826 bytes, sha256 `be3a59ed95fcb009bd86a0091786c26d387cb73f1e5b1913b7a437daac9008fa`)
- `app/src/main/res/mipmap-hdpi/ic_icon_prism_foreground.webp` (20284 bytes, sha256 `bd32c416023dac33aa2cc74f7187613e331ec52d844962c76d4183cd1f7dca83`)
- `app/src/main/res/mipmap-hdpi/ic_icon_prism_round.webp` (5830 bytes, sha256 `14b69ce787ce53a3be3666e7b0ed16eae8adb4a470545f497e3f495d71892c40`)
- `app/src/main/res/mipmap-mdpi/ic_icon_anglefish.webp` (2190 bytes, sha256 `ab6c74d7d1c98cd7d3811697d57154dc886eb5d3b3909552a29fbede40891b1a`)
- `app/src/main/res/mipmap-mdpi/ic_icon_anglefish_foreground.webp` (8070 bytes, sha256 `d586650557c56b1bd7364b5ecdd538d312cfac20279e366f0b392bf6a7dcb2ff`)
- `app/src/main/res/mipmap-mdpi/ic_icon_anglefish_round.webp` (3080 bytes, sha256 `c5d738aa99526657e9215a46ef45c1584892dddb5bd3ddc19ba005e234b1aa49`)
- `app/src/main/res/mipmap-mdpi/ic_icon_anglemagic.webp` (2140 bytes, sha256 `a9b665860befa26ba19341af7c7b39912d0e0ec60cd5b1b7f2f4bb60dafe8eed`)
- `app/src/main/res/mipmap-mdpi/ic_icon_anglemagic_foreground.webp` (7752 bytes, sha256 `c1845cf6dda6af3a5712a1a4c08e6790c072617d41981cb8bb556a9559f1d62e`)
- `app/src/main/res/mipmap-mdpi/ic_icon_anglemagic_round.webp` (3014 bytes, sha256 `d11b7af0f2d6f17716eb4fee40eafe83d5c7996d7f5dc7ed55ca942c2d8efdf6`)
- `app/src/main/res/mipmap-mdpi/ic_icon_butterfly.webp` (1698 bytes, sha256 `67954fd73b3653cfc4260b2e8da6252c3d728038dbd3a18a3b373d909ba14796`)
- `app/src/main/res/mipmap-mdpi/ic_icon_butterfly_foreground.webp` (5612 bytes, sha256 `7b065d7c05d15c8054ea948918513ab412cabeb7be359547d21e1cba645224e9`)
- `app/src/main/res/mipmap-mdpi/ic_icon_butterfly_round.webp` (2434 bytes, sha256 `ee93c6b0e48d020b979b0c63e3df342608c9f0f58a59f61bdf14466c22926fe9`)
- `app/src/main/res/mipmap-mdpi/ic_icon_feather.webp` (2154 bytes, sha256 `abb6954a56e1d9bd1c8e84ef7136e2269875edb769d3fd67fd544fcbecb5e9d5`)
- `app/src/main/res/mipmap-mdpi/ic_icon_feather_foreground.webp` (7652 bytes, sha256 `ae82903d64ed98d41e1256d4d4e73ede44ee362ad0286372e3a005f677201dea`)
- `app/src/main/res/mipmap-mdpi/ic_icon_feather_round.webp` (2768 bytes, sha256 `260c5da9faee6e35a5791ffa8c850bbc8ccc98bb8dbb88024b603cd53d38ce9a`)
- `app/src/main/res/mipmap-mdpi/ic_icon_prism.webp` (2524 bytes, sha256 `45b18465cba9d93baba4bc2c57d8ad0a8be26c9052c5377d9e69cd9a0a64c28a`)
- `app/src/main/res/mipmap-mdpi/ic_icon_prism_foreground.webp` (9398 bytes, sha256 `2e5a0436e829bba7a6f2f204d75a0bd27488a77389a8843eb0e9a82a31743178`)
- `app/src/main/res/mipmap-mdpi/ic_icon_prism_round.webp` (3084 bytes, sha256 `f2307b49d95c9800dc826d4c73b66c063bbfca78fff02894183d6b30d2a97396`)
- `app/src/main/res/mipmap-xhdpi/ic_icon_anglefish.webp` (6508 bytes, sha256 `f3d06bfff54e5893bd2368193a20b543dbaf84f6e0d5dde17afcd742dedbb495`)
- `app/src/main/res/mipmap-xhdpi/ic_icon_anglefish_foreground.webp` (26976 bytes, sha256 `eea7c047bc33e9c76ebefe21027ba30709d5ab0dc9639351959fba797061c546`)
- `app/src/main/res/mipmap-xhdpi/ic_icon_anglefish_round.webp` (8270 bytes, sha256 `b12baf1740822751a5752ba040072052030b2c675fdabbc1910ecdd67cd3bcfe`)
- `app/src/main/res/mipmap-xhdpi/ic_icon_anglemagic.webp` (6404 bytes, sha256 `3d34b496205179e9100a6053768d6fee9bf2f7e72a453e7d8aff5e0489fa9054`)
- `app/src/main/res/mipmap-xhdpi/ic_icon_anglemagic_foreground.webp` (24436 bytes, sha256 `5e2f4fa59f1967c8dc3b73dbe34da560e869b7cf1c7ca1c034c9e0ef34a18ed4`)
- `app/src/main/res/mipmap-xhdpi/ic_icon_anglemagic_round.webp` (8230 bytes, sha256 `c7cfbad1efeaa89a2a0e8132571194aeb6a5e5882c648c60709693363b88203d`)
- `app/src/main/res/mipmap-xhdpi/ic_icon_butterfly.webp` (4798 bytes, sha256 `13bae54c5de7bbef420fb8823d6b48ea52d463a2ab037b3da9a10315faf5e027`)
- `app/src/main/res/mipmap-xhdpi/ic_icon_butterfly_foreground.webp` (18336 bytes, sha256 `bcb7e83052e04924cb92f3237061454ec3b85ba0c4d24544c15c1a8cda61e2e8`)
- `app/src/main/res/mipmap-xhdpi/ic_icon_butterfly_round.webp` (6934 bytes, sha256 `fc881043c2b3584cf9592b534d30cf66d61e2ee944e2dc19e78decb6ccf506fc`)
- `app/src/main/res/mipmap-xhdpi/ic_icon_feather.webp` (6230 bytes, sha256 `229a536e0e99eab969d02f5ac548cba5474288cbec3c0c368c7bb11212e275eb`)
- `app/src/main/res/mipmap-xhdpi/ic_icon_feather_foreground.webp` (25460 bytes, sha256 `69dc862da476e94e88c15fa09ee2a6e38967c28652347952ba7f3c9ed930e793`)
- `app/src/main/res/mipmap-xhdpi/ic_icon_feather_round.webp` (8108 bytes, sha256 `59fccea7dcf79742e5921e8758d8f76a085f8bd67e09f993d517ef2d39ca151d`)
- `app/src/main/res/mipmap-xhdpi/ic_icon_prism.webp` (7616 bytes, sha256 `4b90f260f15cf3d70224381b29db021ce34edd3127e456ab070a353a95dd64be`)
- `app/src/main/res/mipmap-xhdpi/ic_icon_prism_foreground.webp` (33418 bytes, sha256 `8171b31e7b802688d9a8235848553253ea18a24f629529c55119b06fbc53309b`)
- `app/src/main/res/mipmap-xhdpi/ic_icon_prism_round.webp` (9528 bytes, sha256 `4fe13955a40d27eea0c62321113b4bb602246e88262506aa7c3342ff5324d09a`)
- `app/src/main/res/mipmap-xxhdpi/ic_icon_anglefish.webp` (13372 bytes, sha256 `c34633c62137024f9471633c0bf20771598c4e4ed77394c3d285ff82a9972676`)
- `app/src/main/res/mipmap-xxhdpi/ic_icon_anglefish_foreground.webp` (54202 bytes, sha256 `215da0e12d1395b604746116ea860f6d975d6c33de078d4b5a35cba3716b00a5`)
- `app/src/main/res/mipmap-xxhdpi/ic_icon_anglefish_round.webp` (16564 bytes, sha256 `92cecde42287f3bf697b23f90ae116e4f94f57ef1137860cf25aa608e359a307`)
- `app/src/main/res/mipmap-xxhdpi/ic_icon_anglemagic.webp` (12412 bytes, sha256 `259eecd36e67893f14ce5487645bcb568b078b9af9801c637fc40d047c0d9999`)
- `app/src/main/res/mipmap-xxhdpi/ic_icon_anglemagic_foreground.webp` (48648 bytes, sha256 `2d6ec6183209f2f1188cc506789a55461bf128ad472ae3b8f6ff3a0198e86a82`)
- `app/src/main/res/mipmap-xxhdpi/ic_icon_anglemagic_round.webp` (15232 bytes, sha256 `3cd147875098d9ece92a56faeb6ec4f93b61f4a136cdb3dd3082ec48f1067ec5`)
- `app/src/main/res/mipmap-xxhdpi/ic_icon_butterfly.webp` (8944 bytes, sha256 `73c0970a2a8d90ec6c6bb4b27aebb3f3008abecb868cb5ebdd6ed32d675577aa`)
- `app/src/main/res/mipmap-xxhdpi/ic_icon_butterfly_foreground.webp` (36972 bytes, sha256 `79ebd58dcc5148c960d5d8c2a976f9ad0968722487aea39330533e2223a327b6`)
- `app/src/main/res/mipmap-xxhdpi/ic_icon_butterfly_round.webp` (12578 bytes, sha256 `1cdc41961d6036b2d7031e305f98f60256895a1024bd26fb3f0c1cb4d34f2a6d`)
- `app/src/main/res/mipmap-xxhdpi/ic_icon_feather.webp` (12798 bytes, sha256 `49f622305597c3db7abaadf5634608533b86440a9e77222d580f9e3ccf4721b1`)
- `app/src/main/res/mipmap-xxhdpi/ic_icon_feather_foreground.webp` (48430 bytes, sha256 `028671900cc8d66da30bd10a62a482c06a1e95a422532a9245f477c4f51789ad`)
- `app/src/main/res/mipmap-xxhdpi/ic_icon_feather_round.webp` (14678 bytes, sha256 `fe76087c3247059bf63ce09913b64615080b049a3836beb91587b66af6eeccb9`)
- `app/src/main/res/mipmap-xxhdpi/ic_icon_prism.webp` (16286 bytes, sha256 `9fc00e33bd7977041c3312c36857524e5cea7d73ef85691ab16a123c2f641bbe`)
- `app/src/main/res/mipmap-xxhdpi/ic_icon_prism_foreground.webp` (69040 bytes, sha256 `f7ab8da040fb0d08db52bf5459e005fe9e57f9ac37ab0eeac51b27d262c2a355`)
- `app/src/main/res/mipmap-xxhdpi/ic_icon_prism_round.webp` (18164 bytes, sha256 `0820ede1be96a1abd6d41f0ffd86896e423eea79cd4b3ae9f80eef1ebccb511b`)
- `app/src/main/res/mipmap-xxxhdpi/ic_icon_anglefish.webp` (22182 bytes, sha256 `990e3f080b2e9cb4ef145afe1f135328101f0e17fba9d41bbab5a27d3ab3549d`)
- `app/src/main/res/mipmap-xxxhdpi/ic_icon_anglefish_foreground.webp` (87286 bytes, sha256 `663380baca9ef5511a959c77f37fefe095336c03db3d863bda7ec18bb38380e3`)
- `app/src/main/res/mipmap-xxxhdpi/ic_icon_anglefish_round.webp` (26750 bytes, sha256 `03975d2bad3ca9b8eb89dad18c83b086f5e0d7a00e9cb7607555db105402d300`)
- `app/src/main/res/mipmap-xxxhdpi/ic_icon_anglemagic.webp` (20488 bytes, sha256 `4a23523f4828b11bd06b2fd1bb4b722938c7d55b0afa14abd92248c9d5e0804c`)
- `app/src/main/res/mipmap-xxxhdpi/ic_icon_anglemagic_foreground.webp` (80898 bytes, sha256 `aacfaa6e0b5a86c9c6472790f3f0d51c668b009dfc828431f01f0798144302d7`)
- `app/src/main/res/mipmap-xxxhdpi/ic_icon_anglemagic_round.webp` (24396 bytes, sha256 `61a267cd1adc6b48d4d70346d5af1ca4a695fee87175cdc8b9a0891cb89d2d98`)
- `app/src/main/res/mipmap-xxxhdpi/ic_icon_butterfly.webp` (14886 bytes, sha256 `bc2e91a4e06020e3699575c31a55be36becfb481fe31a07eb78844171ffc2b53`)
- `app/src/main/res/mipmap-xxxhdpi/ic_icon_butterfly_foreground.webp` (60550 bytes, sha256 `90ce17ac3eff633da901636fec2b2c777d7f2aab1be5dac27141b1d3b8de58d9`)
- `app/src/main/res/mipmap-xxxhdpi/ic_icon_butterfly_round.webp` (19778 bytes, sha256 `f1f5daab32cabf74c41c3e1a0a5e7c3779a1b78cca29543b65ae6ac106c4c9ae`)
- `app/src/main/res/mipmap-xxxhdpi/ic_icon_feather.webp` (20938 bytes, sha256 `d349f1a4ac389cc6504c870258b38c2ac1183b144710b3352d35b183253f76e1`)
- `app/src/main/res/mipmap-xxxhdpi/ic_icon_feather_foreground.webp` (73682 bytes, sha256 `3a051bddba5af80ea516d13ebe7ece7ed0440b44e2460908857271a27bcf17d5`)
- `app/src/main/res/mipmap-xxxhdpi/ic_icon_feather_round.webp` (23728 bytes, sha256 `53e7d516aafebecc243efe7f91ed66ffa8d03f7d26466ef2f33ac904e41a7a22`)
- `app/src/main/res/mipmap-xxxhdpi/ic_icon_prism.webp` (27408 bytes, sha256 `5cd098498e43e830f515e5b631012d2e01ecdd9345ed24c131c96513bb38ca30`)
- `app/src/main/res/mipmap-xxxhdpi/ic_icon_prism_foreground.webp` (109252 bytes, sha256 `c2bce76bff5d9daf2cf33d56d4f25feca12afb4ca75326f991731f91498db2c7`)
- `app/src/main/res/mipmap-xxxhdpi/ic_icon_prism_round.webp` (30064 bytes, sha256 `9ac2d697b229a16bd47436dee48436dd5bc9e6848613cbefd0760835746e89dc`)
