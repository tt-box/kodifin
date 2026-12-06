package io.github.ttbox.kodifin.kodi

/**
 * Méthodes JSON-RPC Kodi utilisées par Kodifin (API v12+, voir
 * https://kodi.wiki/view/JSON-RPC_API). Regroupées par espace de noms.
 */
object KodiMethod {
    const val PING = "JSONRPC.Ping"
    const val VERSION = "JSONRPC.Version"

    const val INPUT_UP = "Input.Up"
    const val INPUT_DOWN = "Input.Down"
    const val INPUT_LEFT = "Input.Left"
    const val INPUT_RIGHT = "Input.Right"
    const val INPUT_SELECT = "Input.Select"
    const val INPUT_BACK = "Input.Back"
    const val INPUT_HOME = "Input.Home"
    const val INPUT_CONTEXT_MENU = "Input.ContextMenu"
    const val INPUT_INFO = "Input.Info"
    const val INPUT_SHOW_OSD = "Input.ShowOSD"
    const val INPUT_SHOW_CODEC = "Input.ShowCodec"
    const val INPUT_EXECUTE_ACTION = "Input.ExecuteAction"
    const val INPUT_SEND_TEXT = "Input.SendText"

    const val PLAYER_GET_ACTIVE = "Player.GetActivePlayers"
    const val PLAYER_GET_PROPERTIES = "Player.GetProperties"
    const val PLAYER_GET_ITEM = "Player.GetItem"
    const val PLAYER_PLAY_PAUSE = "Player.PlayPause"
    const val PLAYER_STOP = "Player.Stop"
    const val PLAYER_GO_TO = "Player.GoTo"
    const val PLAYER_SEEK = "Player.Seek"
    const val PLAYER_SET_SPEED = "Player.SetSpeed"
    const val PLAYER_OPEN = "Player.Open"
    const val PLAYER_SET_SUBTITLE = "Player.SetSubtitle"
    const val PLAYER_SET_AUDIO_STREAM = "Player.SetAudioStream"
    const val PLAYER_SET_REPEAT = "Player.SetRepeat"
    const val PLAYER_SET_SHUFFLE = "Player.SetShuffle"

    const val PLAYLIST_GET_ITEMS = "Playlist.GetItems"
    const val PLAYLIST_ADD = "Playlist.Add"
    const val PLAYLIST_INSERT = "Playlist.Insert"
    const val PLAYLIST_CLEAR = "Playlist.Clear"
    const val PLAYLIST_REMOVE = "Playlist.Remove"

    const val APP_GET_PROPERTIES = "Application.GetProperties"
    const val APP_SET_VOLUME = "Application.SetVolume"
    const val APP_SET_MUTE = "Application.SetMute"
    const val APP_QUIT = "Application.Quit"

    const val VIDEO_GET_MOVIES = "VideoLibrary.GetMovies"
    const val VIDEO_GET_MOVIE_DETAILS = "VideoLibrary.GetMovieDetails"
    const val VIDEO_GET_EPISODE_DETAILS = "VideoLibrary.GetEpisodeDetails"
    const val VIDEO_GET_TV_SHOWS = "VideoLibrary.GetTVShows"
    const val VIDEO_GET_SEASONS = "VideoLibrary.GetSeasons"
    const val VIDEO_GET_EPISODES = "VideoLibrary.GetEpisodes"
    const val VIDEO_SCAN = "VideoLibrary.Scan"
    const val VIDEO_CLEAN = "VideoLibrary.Clean"

    const val AUDIO_GET_ARTISTS = "AudioLibrary.GetArtists"
    const val AUDIO_GET_ALBUMS = "AudioLibrary.GetAlbums"
    const val AUDIO_GET_SONGS = "AudioLibrary.GetSongs"
    const val AUDIO_SCAN = "AudioLibrary.Scan"
    const val AUDIO_CLEAN = "AudioLibrary.Clean"

    const val GUI_ACTIVATE_WINDOW = "GUI.ActivateWindow"
    const val GUI_SHOW_NOTIFICATION = "GUI.ShowNotification"
    const val GUI_SET_FULLSCREEN = "GUI.SetFullscreen"
    const val GUI_GET_PROPERTIES = "GUI.GetProperties"

    const val SYSTEM_SHUTDOWN = "System.Shutdown"
    const val SYSTEM_REBOOT = "System.Reboot"
    const val SYSTEM_SUSPEND = "System.Suspend"
    const val SYSTEM_HIBERNATE = "System.Hibernate"
    const val SYSTEM_GET_PROPERTIES = "System.GetProperties"

    const val FILES_PREPARE_DOWNLOAD = "Files.PrepareDownload"
    const val PVR_GET_CHANNEL_GROUPS = "PVR.GetChannelGroups"
    const val PVR_GET_CHANNELS = "PVR.GetChannels"
    const val ADDONS_GET_ADDONS = "Addons.GetAddons"
    const val ADDONS_EXECUTE = "Addons.ExecuteAddon"
    const val FAVOURITES_GET = "Favourites.GetFavourites"
    const val SETTINGS_GET_VALUE = "Settings.GetSettingValue"
    const val XBMC_GET_INFO_LABELS = "XBMC.GetInfoLabels"
}
