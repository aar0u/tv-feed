package main

const (
	resetColor = "\033[0m"
	greenColor = "\033[1;32m"
	yellowColor = "\033[1;33m"
)

func green(text string) string {
	return greenColor + text + resetColor
}

func yellow(text string) string {
	return yellowColor + text + resetColor
}
