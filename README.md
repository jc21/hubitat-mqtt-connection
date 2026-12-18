# Hubitat MQTT Connection (Updated)

> [!NOTE]
> Originally written by [Kirk Rader](https://github.com/parasaurolophus/hubitat-mqtt-connection), then archived in 2020, this fork significantly
> updates the MQTT driver with the latest support in Hubitat, fixes and new drivers.

Hubitat drivers that wrap `interfaces.mqtt` and expose publish and subscribe to Rule Machine.

This is a basic broker bridge, not a Homie or Home Assistant discovery app. The hub client is MQTT 3.1.1 only. It accepts `tcp://host:port` and `ssl://host:port`. It does not speak MQTT 5, WebSockets, or `mqtts://`. Bridge those brokers in Mosquitto or Node-RED.

QoS 2 is allowed but rejected by AWS IoT, HiveMQ Cloud, Azure, and some other brokers. Use 0 or 1. Payloads stored on a device are truncated at 1024 characters. Binary payloads are not supported.

Mosquitto 2.0 and newer disable anonymous listeners. Set a username unless the broker still allows anonymous access. Passwords and client certificates are stored in plain text on the hub.

## Install

Hubitat 2.2.5 or newer. In Hubitat Package Manager, install from this URL after these files are on `main`:

`https://raw.githubusercontent.com/jc21/hubitat-mqtt-connection/main/packageManifest.json`

Or import each raw file under Drivers Code:

- [mqtt-connection-driver.groovy](https://raw.githubusercontent.com/jc21/hubitat-mqtt-connection/main/mqtt-connection-driver.groovy)
- [mqtt-handler-driver.groovy](https://raw.githubusercontent.com/jc21/hubitat-mqtt-connection/main/mqtt-handler-driver.groovy)
- [mqtt-switch-handler-driver.groovy](https://raw.githubusercontent.com/jc21/hubitat-mqtt-connection/main/mqtt-switch-handler-driver.groovy)
- [mqtt-contact-handler-driver.groovy](https://raw.githubusercontent.com/jc21/hubitat-mqtt-connection/main/mqtt-contact-handler-driver.groovy)
- [mqtt-motion-handler-driver.groovy](https://raw.githubusercontent.com/jc21/hubitat-mqtt-connection/main/mqtt-motion-handler-driver.groovy)
- [mqtt-presence-handler-driver.groovy](https://raw.githubusercontent.com/jc21/hubitat-mqtt-connection/main/mqtt-presence-handler-driver.groovy)
- [mqtt-temperature-handler-driver.groovy](https://raw.githubusercontent.com/jc21/hubitat-mqtt-connection/main/mqtt-temperature-handler-driver.groovy)

The generic handler is enough for custom-attribute rules. Install the matching typed driver before creating that handler type. Existing devices keep the `jc21` namespace, so replacing the driver code updates them in place. Save Preferences on the connection device once so subscriptions are rebuilt from the child devices.

## Connection

Create a virtual device with type MQTT Connection. Set the broker URL, including the port, then Save Preferences. Wait until Current States shows `connection: connected`.

![](images/add-virtual-device.png)

![](images/new-device.png)

![](images/mqtt-connection-preferences.png)

![](images/connected.png)

The screenshot still shows the old `connected` state variable. That variable is gone. Use the `connection` attribute.

Preferences also cover last will and birth, clean session, TLS 1.1 or 1.2, a CA certificate, a client certificate plus private key, and `ignoreSSLIssues`. Leave certificate checking on unless the broker is private and its certificate cannot be validated. Last will defaults to retained `disconnected` on `hubitat/lwt`. On connect the driver publishes retained `connected` to that topic. Clear the birth message to skip it. Because a broker sends the last will only when a connection drops unexpectedly, the driver also publishes the last will message itself before `disconnect`, `reconnect`, or removing the device.

The generated client id is `hubitat-` plus 15 hex characters, within the 23-character limit some brokers enforce.

`connect` attaches if the socket is down. `reconnect` and Refresh drop the socket and open it again. `disconnect` stops automatic reconnect, including after saving preferences or a hub reboot, until you run `connect`. A watchdog checks every 5 minutes for a connection that dropped without a status message.

## Handlers

On the connection device, run `addHandler`. Type is `generic`, `switch`, `contact`, `motion`, `presence`, or `temperature`. QoS above 2 is rejected. The same topic filter can feed more than one child. `+` matches one level and `#` matches the rest, and `#` must be last.

`deleteHandler` and `replaceTopic` take the child name or its device network id. Do not delete a component child from the device list. Use `deleteHandler`.

![](images/add-handler.png)

![](images/device-list.png)

Each delivered message sets:

- `payload`, forced so a repeated value still generates an event
- `receivedTopic`, the topic the broker delivered, as an event only when it changes
- `timestamp`, the hub local time, also forced
- `topic`, the subscription filter

`payload` is the body, or the dotted JSON value when the child JSON key is set. A chatty topic should set a minimum interval, on the child or as the connection default. Messages inside the interval are dropped, except when a switch, contact, motion, or presence child changes state. Those always get through. Throttle and duplicate tracking is kept in memory, so it starts fresh after a hub reboot. Ignore duplicate payloads only when a repeated message should not trigger a rule. Save the child preferences after changing them. Until then, the connection defaults apply. Clearing a field and saving goes back to the default.

Typed children also set the native attribute when the payload matches a comma-separated list. Matching ignores case.

| Type | Attribute | Default match |
| --- | --- | --- |
| switch | `switch` `on` / `off` | `on,true,1,yes` / `off,false,0,no` |
| contact | `contact` `open` / `closed` | `open,on,false` / `closed,off,true` |
| motion | `motion` `active` / `inactive` | `active,on,true,1` / `inactive,off,false,0` |
| presence | `presence` `present` / `not present` | `present,home,on,true,1` / `not present,away,off,false,0` |
| temperature | `temperature` number | unit `F` or `C`, otherwise the hub scale |

Contact maps `true` to closed to match Zigbee2MQTT, whose `contact` field is `true` when the door is shut. If your device sends `true` for open, swap the lists on the child. `1` and `0` are not mapped for contact because devices disagree on what they mean.

A switch can publish from `on()` and `off()` when its command topic is set. Leave that blank for a read-only mirror. When the command topic is set and the publish fails, for example while disconnected, the switch keeps its current state. Use a different command topic than the status topic, usually with `/set` appended, so a rule that reacts to the switch does not publish back onto the topic that triggered it.

## Rule Machine

Publish with Run Custom Action. Choose capability Actuator, the MQTT Connection device, and `publish`. `retain` accepts `true`, `false`, `1`, `0`, `yes`, or `no`.

![](images/publish.png)

![](images/mode-changed-rule.png)

Trigger on a handler custom attribute, or on the native switch, contact, motion, presence, or temperature attribute. Use `timestamp` or `payload` when the same body must fire the rule again. `%value%` is the new attribute value.

![](images/set-mode-rule.png)

![](images/my-handler.png)

## Flow

![](images/mqtt-flow.svg)

The connection subscribes after `mqttClientStatus` reports success, then matches the delivered topic against each child's filter. Child topic and QoS are stored on the child, so a hub reboot can resubscribe without the old in-memory map. Reconnect uses `runIn` and backs off from 10 seconds to 60. It does not block the hub thread.

Saving preferences reconnects only when broker, credentials, last will, birth, or TLS settings change. Turning debug logging off does not drop the socket. Debug logging turns itself off after 30 minutes.
