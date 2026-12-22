run:
	scala-cli run . --main-class main

graal:
	scala-cli --power package --native-image . --main-class main -o migrate -- \
		--no-fallback \
		-march=native \
		-R:MaxHeapSize=256m

fmt:
	scala-cli format
