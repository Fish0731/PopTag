package bnbemu

import bnbemu.gm.CharacterRegistry
import bnbemu.gm.ClassicMapRegistry
import bnbemu.gm.GmBootstrap
import bnbemu.gm.NativeQuestService
import bnbemu.gm.ProgressionService
import bnbemu.netty.NettyServer

var nextUserId = 1

fun main() {
    CharacterRegistry.installShopCards()
    ClassicMapRegistry.installClassicMaps()
    NativeQuestService.prewarm()
    ProgressionService.prewarm()

    NettyServer.start()
    GmBootstrap.start()
}