// Command nexora-process handles one bounded JSON request over SSH stdin.
package main

import (
	"encoding/json"
	"os"

	"nexora/server/internal/processcontrol"
)

func main() {
	result := "invalid_request"
	if len(os.Args) == 1 {
		result = processcontrol.Run(os.Stdin)
	}
	_ = json.NewEncoder(os.Stdout).Encode(map[string]string{"result": result})
}
