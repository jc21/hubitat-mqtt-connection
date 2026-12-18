// Copyright (C) Kirk Rader 2019
// Modified 2026. See LICENSE.txt for licensing terms of this software.

metadata {
  definition (
    name: "MQTT Motion Handler",
    namespace: "jc21",
    author: "Kirk Rader and Jamie Curnow",
    singleThreaded: true,
    importUrl: "https://raw.githubusercontent.com/jc21/hubitat-mqtt-connection/main/mqtt-motion-handler-driver.groovy"
  ) {
    capability "Sensor"
    capability "Motion Sensor"

    attribute "payload", "STRING"
    attribute "topic", "STRING"
    attribute "receivedTopic", "STRING"
    attribute "timestamp", "STRING"
  }

  preferences {
    input name: "activeValue", type: "text", title: "Active values", description: "Comma-separated", defaultValue: "active,ON,on,true,1", required: false
    input name: "inactiveValue", type: "text", title: "Inactive values", description: "Comma-separated", defaultValue: "inactive,OFF,off,false,0", required: false
    input name: "jsonKey", type: "text", title: "JSON key", description: "Optional dotted key extracted before matching", required: false
    input name: "minInterval", type: "number", title: "Minimum seconds between events", required: false
    input name: "ignoreDuplicates", type: "bool", title: "Ignore duplicate payloads", required: false
  }
}

def installed() {}

def updated() {
  persist("activeValue")
  persist("inactiveValue")
  persist("jsonKey")
  persist("minInterval")
  persist("ignoreDuplicates")
}

def persist(String key) {
  def value = settings?."${key}"
  // Write "" for a cleared field so the parent falls back to its default instead of a stale value.
  device.updateDataValue(key, value == null ? "" : value.toString())
}
