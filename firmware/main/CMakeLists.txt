idf_component_register(
    SRCS "main.c" "board.c" "audio_in.c" "adpcm.c" "ble_mic.c" "buttons.c"
    INCLUDE_DIRS "."
    REQUIRES driver bt nvs_flash esp_timer
)
